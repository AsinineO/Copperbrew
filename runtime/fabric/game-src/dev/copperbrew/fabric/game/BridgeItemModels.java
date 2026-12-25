package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import net.minecraft.client.renderer.item.ClientItem;
import net.minecraft.client.renderer.item.ItemModel;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.resources.model.ClientItemInfoLoader;
import net.minecraft.client.resources.model.ModelBaker;
import net.minecraft.client.resources.model.ResolvedModel;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;

/**
 * Items whose model the mods' own code decides (a mod's item model type, property or tint
 * source): the item definition is decoded and baked as Minecraft's {@code ModelManager} does, one
 * item at a time when first asked, and resolved for a stack by Minecraft's own
 * {@code ItemModelResolver}. What that draws, flat sprite layers with their tints and offsets, is
 * what Horizon draws (its special model renderer names a pack model per sprite).
 *
 * <p>Nothing is stitched: sprites are {@link BridgeAtlas}'s stand-ins, which know their names.
 */
final class BridgeItemModels {
    private BridgeItemModels() {
    }

    private static boolean loaded;
    private static Map<Identifier, ClientItem> items = Map.of();
    private static Map<Identifier, ResolvedModel> models = Map.of();
    private static ResolvedModel missing;
    private static final Map<Identifier, ItemModel> BAKED = new ConcurrentHashMap<>();
    private static ItemModelResolver resolver;
    private static ItemModel missingItem;

    /** The item model types, properties and tint sources (vanilla's, then the mods' as NeoForge posts them), and the item definitions. */
    private static void load() {
        blockStates();
    }

    private static net.minecraft.client.resources.model.BlockStateModelLoader.LoadedModels blockStates;
    private static Map<?, ?> standalone = Map.of();

    /** The block states' models as the mods' plugins leave them, read with the items'. */
    static synchronized net.minecraft.client.resources.model.BlockStateModelLoader.LoadedModels blockStates() {
        if (loaded) {
            return blockStates;
        }
        loaded = true;
        // ClientBootstrap's registries: NeoForge's copies post the mods' registration events
        // (RegisterItemModelsEvent and the rest); on Fabric the mods' entrypoints filled them.
        for (String name : List.of("net.minecraft.client.renderer.item.ItemModels",
                "net.minecraft.client.renderer.special.SpecialModelRenderers",
                "net.minecraft.client.color.item.ItemTintSources",
                "net.minecraft.client.renderer.item.properties.select.SelectItemModelProperties",
                "net.minecraft.client.renderer.item.properties.conditional.ConditionalItemModelProperties",
                "net.minecraft.client.renderer.item.properties.numeric.RangeSelectItemModelProperties")) {
            try {
                Class.forName(name).getMethod("bootstrap").invoke(null);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Throwable cause = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
                System.err.println("Copperbrew: " + name + ".bootstrap failed: " + cause);
            }
        }
        try {
            BridgeResources resources = new BridgeResources("assets");
            Executor now = Runnable::run;
            Object plugins = fabricPlugins(resources, now);
            var infos = modified(plugins, "modifyItemModelsOnLoad", ClientItemInfoLoader.scheduleLoad(resources, now).join());
            blockStates = modified(plugins, "modifyBlockModelsOnLoad",
                    net.minecraft.client.resources.model.BlockStateModelLoader.loadBlockStates(resources, now).join());
            Class<?> manager = net.minecraft.client.resources.model.ModelManager.class;
            Method loadBlockModels = manager.getDeclaredMethod("loadBlockModels",
                    net.minecraft.server.packs.resources.ResourceManager.class, Executor.class);
            loadBlockModels.setAccessible(true);
            Object blockModels = modified(plugins, "modifyModelsOnLoad", ((CompletableFuture<?>) loadBlockModels.invoke(null, resources, now)).join());
            Object alone = null;
            try {
                alone = ((CompletableFuture<?>) Class.forName("net.neoforged.neoforge.client.model.standalone.StandaloneModelLoader")
                        .getMethod("load", Executor.class).invoke(null, now)).join();
                standalone = (Map<?, ?>) alone.getClass().getMethod("models").invoke(alone);
            } catch (ClassNotFoundException e) {
                // Not NeoForge.
            }
            Method discover = java.util.Arrays.stream(manager.getDeclaredMethods()).filter(m -> m.getName().equals("discoverModelDependencies"))
                    .max(java.util.Comparator.comparingInt(Method::getParameterCount)).orElseThrow();
            discover.setAccessible(true);
            // The models the plugins add are found through this, as Fabric's hook in there does.
            @SuppressWarnings("unchecked")
            var current = plugins == null ? null : (ThreadLocal<Object>) plugins.getClass().getField("CURRENT").get(null);
            if (current != null) {
                current.set(plugins);
            }
            Object resolved;
            try {
                resolved = alone == null ? discover.invoke(null, blockModels, blockStates, infos) : discover.invoke(null, blockModels, blockStates, infos, alone);
            } finally {
                if (current != null) {
                    current.remove();
                }
            }
            Method modelsOf = resolved.getClass().getDeclaredMethod("models");
            Method missingOf = resolved.getClass().getDeclaredMethod("missing");
            modelsOf.setAccessible(true);
            missingOf.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<Identifier, ResolvedModel> found = (Map<Identifier, ResolvedModel>) modelsOf.invoke(resolved);
            items = infos.contents();
            models = found;
            missing = (ResolvedModel) missingOf.invoke(resolved);
            System.err.println("Copperbrew: " + items.size() + " item definitions, " + models.size() + " models read for the mods' item models");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
            System.err.println("Copperbrew: the item definitions were not read: " + cause);
            cause.printStackTrace();
        }
        return blockStates;
    }

    /**
     * Fabric's model loading plugins, prepared as its hook in {@code ModelManager.reload} does:
     * mods add and change models, block states and item definitions there. Null without that API.
     */
    private static Object fabricPlugins(net.minecraft.server.packs.resources.ResourceManager resources, Executor now)
            throws ReflectiveOperationException {
        String api = "net.fabricmc.fabric.impl.client.model.loading.";
        Class<?> manager;
        try {
            manager = Class.forName(api + "ModelLoadingPluginManager");
        } catch (ClassNotFoundException e) {
            return null;
        }
        var state = new net.minecraft.server.packs.resources.PreparableReloadListener.SharedState(resources);
        Object plugins = ((CompletableFuture<?>) manager.getMethod("preparePlugins", state.getClass(), Executor.class)
                .invoke(null, state, now)).join();
        return Class.forName(api + "ModelLoadingEventDispatcher").getConstructor(List.class).newInstance(plugins);
    }

    @SuppressWarnings("unchecked")
    private static <T> T modified(Object plugins, String how, T loaded) throws ReflectiveOperationException {
        if (plugins == null) {
            return loaded;
        }
        for (Method m : plugins.getClass().getMethods()) {
            if (m.getName().equals(how)) {
                return (T) m.invoke(plugins, loaded);
            }
        }
        return loaded;
    }

    /** {@code ModelManager.getItemModel}: the item's definition, baked when first asked. */
    static ItemModel model(Identifier id) {
        load();
        ItemModel baked = BAKED.get(id);
        if (baked != null) {
            return baked;
        }
        ClientItem item = items.get(id);
        if (item == null) {
            return missingItem();
        }
        try {
            baked = item.model().bake(context(item), new org.joml.Matrix4f());
        } catch (RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the model of item " + id + " was not baked: " + e);
            baked = missingItem();
        }
        BAKED.put(id, baked);
        return baked;
    }

    /** {@code ModelManager.getItemProperties}. */
    static ClientItem.Properties properties(Identifier id) {
        load();
        ClientItem item = items.get(id);
        return item != null ? item.properties() : ClientItem.Properties.DEFAULT;
    }

    private static synchronized ItemModel missingItem() {
        if (missingItem == null) {
            var particle = new net.minecraft.client.resources.model.sprite.Material.Baked(
                    BridgeAtlas.sprite(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS, Identifier.withDefaultNamespace("missingno")), false);
            missingItem = new net.minecraft.client.renderer.item.MissingItemModel(List.of(),
                    new net.minecraft.client.renderer.item.ModelRenderProperties(false, particle,
                            net.minecraft.client.resources.model.cuboid.ItemTransforms.NO_TRANSFORMS));
        }
        return missingItem;
    }

    private static ItemModel.BakingContext context(ClientItem item) {
        return new ItemModel.BakingContext(new Baker(), net.minecraft.client.model.geom.EntityModelSet.vanilla(),
                id -> BridgeAtlas.sprite(id.atlasLocation(), id.texture()), null,
                (net.minecraft.client.renderer.item.MissingItemModel) missingItem(), item.registrySwapper());
    }

    /** NeoForge's models of no block or item, by their keys, each baked when first asked for. */
    static final class Standalone extends java.util.AbstractMap<Object, Object> {
        private final Map<Object, Object> baked = new HashMap<>();

        @Override
        public synchronized Object get(Object key) {
            load();
            Object model = baked.get(key);
            if (model == null && standalone.get(key) instanceof Object unbaked) {
                try {
                    net.minecraft.client.resources.model.ModelDebugName name = key::toString;
                    model = Class.forName("net.neoforged.neoforge.client.model.standalone.UnbakedStandaloneModel")
                            .getMethod("bake", ModelBaker.class, net.minecraft.client.resources.model.ModelDebugName.class).invoke(unbaked, new Baker(), name);
                    baked.put(key, model);
                } catch (ReflectiveOperationException e) {
                    System.err.println("Copperbrew: model " + key + " was not baked: " + (e.getCause() == null ? e : e.getCause()));
                }
            }
            return model;
        }

        @Override
        public java.util.Set<Entry<Object, Object>> entrySet() {
            return baked.entrySet();
        }
    }

    static ModelBaker baker() {
        load();
        return new Baker();
    }

    /** {@code ModelBakery}'s baker, for one item: models by id, materials as stand-in sprites, shared work kept. */
    private static final class Baker implements ModelBaker {
        private final Map<SharedOperationKey<?>, Object> shared = new HashMap<>();

        @Override
        public ResolvedModel getModel(Identifier id) {
            ResolvedModel model = models.get(id);
            return model != null ? model : missing;
        }

        @Override
        public net.minecraft.client.renderer.block.dispatch.BlockStateModelPart missingBlockModelPart() {
            return null;
        }

        @Override
        public net.minecraft.client.resources.model.sprite.MaterialBaker materials() {
            try {
                return Allocate.instance(BridgeModels.StandInBaker.class);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public Interner interner() {
            return new Interner() {
                @Override
                public org.joml.Vector3fc vector(org.joml.Vector3fc v) {
                    return v;
                }

                @Override
                public BakedQuad.MaterialInfo materialInfo(BakedQuad.MaterialInfo info) {
                    return info;
                }
            };
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T compute(SharedOperationKey<T> key) {
            Object value = shared.get(key);
            if (value == null) {
                value = key.compute(this);
                shared.put(key, value);
            }
            return (T) value;
        }
    }

    private static synchronized ItemModelResolver resolver() throws ReflectiveOperationException {
        if (resolver == null) {
            resolver = new ItemModelResolver(BridgeModels.modelManager());
        }
        return resolver;
    }

    static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    /** The layers Minecraft's resolver makes of the stack's model there. */
    static Object[] resolve(ItemStack stack, ItemDisplayContext context) throws ReflectiveOperationException {
        var state = new ItemStackRenderState();
        resolver().updateForTopItem(state, stack, context, null, null, 0);
        Object[] layers = (Object[]) field(ItemStackRenderState.class, "layers").get(state);
        return java.util.Arrays.copyOf(layers, field(ItemStackRenderState.class, "activeLayerCount").getInt(state));
    }

    /**
     * What the item's model draws for {@code stack} in a screen: each sprite drawn, in order, with
     * its tint (ARGB, -1 for none) and how far its layer is moved from where a flat item's would
     * be (in blocks), as {@code {"parts":[{"sprite","tint","offset"}]}}; {@code "special": true}
     * if part of it is drawn by a renderer's code instead.
     */
    static JsonObject layers(ItemStack stack) {
        JsonObject out = new JsonObject();
        JsonArray parts = new JsonArray();
        out.add("parts", parts);
        try {
            Object[] layers = resolve(stack, ItemDisplayContext.GUI);
            Class<?> layerClass = ItemStackRenderState.LayerRenderState.class;
            Field quadsField = field(layerClass, "quads");
            Field tintsField = field(layerClass, "tintLayers");
            Field specialField = field(layerClass, "specialRenderer");
            for (Object layer : layers) {
                if (specialField.get(layer) != null) {
                    out.addProperty("special", true);
                }
                var quads = (net.minecraft.client.resources.model.geometry.ItemQuads) quadsField.get(layer);
                var tints = (it.unimi.dsi.fastutil.ints.IntList) tintsField.get(layer);
                if (quads == null) {
                    continue;
                }
                // Each sprite (with its tint) once, in the order first drawn; its offset from the
                // corner of its front and back faces, which a flat item's has at 0.
                Map<String, float[]> seen = new LinkedHashMap<>();
                Map<String, Integer> tintOf = new HashMap<>();
                for (BakedQuad quad : quads.all()) {
                    var info = quad.materialInfo();
                    Identifier sprite = info.sprite().contents().name();
                    int index = info.tintIndex();
                    int tint = index >= 0 && tints != null && index < tints.size() ? tints.getInt(index) : -1;
                    String key = sprite + "|" + tint;
                    float[] min = seen.computeIfAbsent(key, k -> new float[] {Float.MAX_VALUE, Float.MAX_VALUE});
                    tintOf.put(key, tint);
                    var dir = quad.direction();
                    if (dir == net.minecraft.core.Direction.SOUTH || dir == net.minecraft.core.Direction.NORTH) {
                        for (int v = 0; v < 4; v++) {
                            var p = quad.position(v);
                            min[0] = Math.min(min[0], p.x());
                            min[1] = Math.min(min[1], p.y());
                        }
                    }
                }
                for (var e : seen.entrySet()) {
                    JsonObject part = new JsonObject();
                    part.addProperty("sprite", e.getKey().substring(0, e.getKey().lastIndexOf('|')));
                    part.addProperty("tint", tintOf.get(e.getKey()));
                    float[] min = e.getValue();
                    JsonArray offset = new JsonArray();
                    offset.add(min[0] == Float.MAX_VALUE || Math.abs(min[0]) > 0.5f ? 0f : min[0]);
                    offset.add(min[1] == Float.MAX_VALUE || Math.abs(min[1]) > 0.5f ? 0f : min[1]);
                    offset.add(0f);
                    part.add("offset", offset);
                    parts.add(part);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
            String key = BuiltInRegistries.ITEM.getKey(stack.getItem()) + " " + cause;
            if (FAILED.add(key)) {
                System.err.println("Copperbrew: the model of " + key + " was not resolved");
                for (var line : cause.getStackTrace()) {
                    System.err.println("    at " + line);
                    if (line.getClassName().startsWith("dev.copperbrew")) {
                        break;
                    }
                }
            }
            out.addProperty("error", cause.toString());
        }
        return out;
    }

    private static final java.util.Set<String> FAILED = ConcurrentHashMap.newKeySet();
}
