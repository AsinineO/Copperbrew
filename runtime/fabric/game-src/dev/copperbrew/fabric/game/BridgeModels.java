package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;

/**
 * The mods' creatures as their own client code draws them. Each creature type's renderer (the one
 * the mod registers) is made here, in Java, with the mod's model layers; its model is sent to
 * Horizon once (its parts, boxes and texture), and each server tick the renderer poses the model
 * for each twin by its own code ({@code extractRenderState} and {@code setupAnim}), and Horizon
 * draws the body with those poses.
 *
 * Parts are walked in the order of their names, at export and at each pose, so a pose is a plain
 * list of numbers in the model's order.
 */
public final class BridgeModels {
    private BridgeModels() {
    }

    private static Map<EntityType<?>, LivingEntityRenderer<?, ?, ?>> renderers;
    private static EntityRendererProvider.Context context;

    /**
     * The mods register their renderers as the client starts (NeoForge's
     * {@code EntityRenderersEvent.RegisterRenderers}; Fabric's registry fills vanilla's map as the
     * mods' client entrypoints run).
     */
    private static void registerRenderers() {
        try {
            Class<?> loader = Class.forName("net.neoforged.fml.ModLoader");
            var post = loader.getMethod("postEvent", Class.forName("net.neoforged.bus.api.Event"));
            // Their model layers first (NeoForge keeps them for vanilla's model set), then the renderers.
            for (String name : List.of("event.EntityRenderersEvent$RegisterLayerDefinitions", "event.EntityRenderersEvent$CreateSkullModels",
                    "event.EntityRenderersEvent$RegisterRenderers", "renderstate.RegisterRenderStateModifiersEvent")) {
                Class<?> event = Class.forName("net.neoforged.neoforge.client." + name);
                Object[] with = {};
                Map<Object, Object> faces = new HashMap<>(); // filled apart: a mod may have put its own there itself by now
                if (name.endsWith("SkullModels")) {
                    Field heads = Class.forName("net.neoforged.neoforge.client.ClientHooks").getDeclaredField("skullModelsByType");
                    heads.setAccessible(true);
                    with = new Object[] {heads.get(null), faces};
                }
                try {
                    post.invoke(null, event.getConstructors()[0].newInstance(with));
                } catch (java.lang.reflect.InvocationTargetException e) {
                    System.err.println("Copperbrew: a mod's part in " + name + " failed: " + e.getCause());
                }
                if (!faces.isEmpty()) {
                    Field skins = net.minecraft.client.renderer.blockentity.SkullBlockRenderer.class.getDeclaredField("SKIN_BY_TYPE");
                    skins.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    var all = (Map<Object, Object>) skins.get(null);
                    faces.forEach(all::putIfAbsent);
                }
            }
            BridgeClient.models();
            addLayers(post);
        } catch (ClassNotFoundException notNeoForge) {
            // Fabric: already registered.
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the mods' renderers were not registered: " + e);
        }
    }

    /**
     * NeoForge's {@code EntityRenderersEvent.AddLayers}, which Minecraft posts once its renderers
     * are made: mods add layers to renderers there, and bake renderers of their own from its
     * context (Twilight Forest's for a Naga's segments and a Hydra's heads). Its map holds the mod
     * creatures' renderers, made now, so the layers added stay on the renderers the bridge poses.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void addLayers(java.lang.reflect.Method post) {
        try {
            Field field = net.minecraft.client.renderer.entity.EntityRenderers.class.getDeclaredField("PROVIDERS");
            field.setAccessible(true);
            var providers = (Map<EntityType<?>, EntityRendererProvider<?>>) field.get(null);
            Map<EntityType<?>, net.minecraft.client.renderer.entity.EntityRenderer<?, ?>> made = new HashMap<>();
            for (EntityType<?> type : List.copyOf(providers.keySet())) {
                if (!"minecraft".equals(BuiltInRegistries.ENTITY_TYPE.getKey(type).getNamespace())) {
                    LivingEntityRenderer<?, ?, ?> renderer = renderer(type);
                    if (renderer != null) {
                        made.put(type, renderer);
                    }
                }
            }
            Class<?> event = Class.forName("net.neoforged.neoforge.client.event.EntityRenderersEvent$AddLayers");
            post.invoke(null, event.getConstructors()[0].newInstance(made, new HashMap<>(), new HashMap<>(), context()));
        } catch (java.lang.reflect.InvocationTargetException e) {
            note("adding the mods' render layers stopped: " + e.getCause());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            note("the mods' render layers were not added: " + e);
        }
    }

    /** A renderer context with the model layers (vanilla's and the mods'); the rest is not needed to pose a model. */
    private static EntityRendererProvider.Context context() throws ReflectiveOperationException {
        if (context == null) {
            var made = Allocate.instance(EntityRendererProvider.Context.class);
            Field models = EntityRendererProvider.Context.class.getDeclaredField("modelSet");
            models.setAccessible(true);
            models.set(made, net.minecraft.client.model.geom.EntityModelSet.vanilla());
            // Renderers read the dispatcher's camera (name tags, distance): one with no camera,
            // as Minecraft's is before a level is drawn, so name tags are left out.
            Field dispatcher = EntityRendererProvider.Context.class.getDeclaredField("entityRenderDispatcher");
            dispatcher.setAccessible(true);
            dispatcher.set(made, dispatcher());
            Field atlases = EntityRendererProvider.Context.class.getDeclaredField("atlasManager");
            atlases.setAccessible(true);
            atlases.set(made, BridgeAtlas.manager());
            Field items = EntityRendererProvider.Context.class.getDeclaredField("itemModelResolver");
            items.setAccessible(true);
            items.set(made, Allocate.instance(BridgeBlockRenders.RecordingItems.class));
            Field resources = EntityRendererProvider.Context.class.getDeclaredField("resourceManager");
            resources.setAccessible(true);
            resources.set(made, new BridgeResources("assets"));
            Field blocks = EntityRendererProvider.Context.class.getDeclaredField("blockModelResolver");
            blocks.setAccessible(true);
            blocks.set(made, new net.minecraft.client.renderer.block.BlockModelResolver(modelManager()));
            Field skins = EntityRendererProvider.Context.class.getDeclaredField("playerSkinRenderCache");
            skins.setAccessible(true);
            skins.set(made, skins());
            var armour = new net.minecraft.client.resources.model.EquipmentAssetManager();
            net.minecraft.server.packs.resources.SimpleReloadInstance.of(new BridgeResources("assets"), List.of(armour), Runnable::run, Runnable::run,
                    java.util.concurrent.CompletableFuture.completedFuture(net.minecraft.util.Unit.INSTANCE)).done().join();
            Field assets = EntityRendererProvider.Context.class.getDeclaredField("equipmentAssets");
            assets.setAccessible(true);
            assets.set(made, armour);
            Field worn = EntityRendererProvider.Context.class.getDeclaredField("equipmentRenderer");
            worn.setAccessible(true);
            // shortcut: no palettes, so armour with a trim is not drawn; mix them when a mod's mob wears one
            worn.set(made, new net.minecraft.client.renderer.entity.layers.EquipmentLayerRenderer(armour, null));
            context = made;
        }
        return context;
    }

    /** The mods' renderers (creatures' and block entities'), registered once. */
    static synchronized void registerOnce() {
        if (renderers == null) {
            renderers = new HashMap<>();
            registerRenderers();
        }
        BridgeClientReload.runOnce();
    }

    /** The renderer of a mod creature type, or null if it has none that poses one model. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static synchronized LivingEntityRenderer<?, ?, ?> renderer(EntityType<?> type) {
        if (renderers == null) {
            renderers = new HashMap<>();
            registerRenderers();
        }
        if (renderers.containsKey(type)) {
            return renderers.get(type);
        }
        LivingEntityRenderer<?, ?, ?> made = entityRenderer(type) instanceof LivingEntityRenderer<?, ?, ?> living ? living : null;
        renderers.put(type, made);
        return made;
    }

    private static final Map<EntityType<?>, net.minecraft.client.renderer.entity.EntityRenderer<?, ?>> ALL = new HashMap<>();

    /** The renderer of a mod's entity type, whatever it draws; null if it has none. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static synchronized net.minecraft.client.renderer.entity.EntityRenderer<?, ?> entityRenderer(EntityType<?> type) {
        registerOnce();
        if (!ALL.containsKey(type)) {
            net.minecraft.client.renderer.entity.EntityRenderer<?, ?> made = null;
            try {
                Field field = net.minecraft.client.renderer.entity.EntityRenderers.class.getDeclaredField("PROVIDERS");
                field.setAccessible(true);
                EntityRendererProvider provider = ((Map<EntityType<?>, EntityRendererProvider<?>>) field.get(null)).get(type);
                made = provider == null ? null : provider.create(context());
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                System.err.println("Copperbrew: no renderer for " + BuiltInRegistries.ENTITY_TYPE.getKey(type) + ": " + e);
            }
            ALL.put(type, made);
        }
        return ALL.get(type);
    }

    /** What each twin's renderer last drew, as sent. */
    private static final Map<net.minecraft.world.entity.Entity, String> DRAWN = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** {@code draw}: the faces and items the twin's renderer drew, when they changed since the last tick. */
    private static void drawn(net.minecraft.world.entity.Entity twin, JsonArray ops, JsonObject out) {
        if (ops != null) {
            String now = Faces.pack(ops).toString();
            if (!now.equals(DRAWN.put(twin, now))) {
                out.add("draw", ops);
            }
        }
    }

    /** The way the nearest player looks: what turns to the camera turns to them. */
    static org.joml.Quaternionf camera(net.minecraft.world.entity.Entity twin) {
        net.minecraft.world.entity.Entity nearest = null;
        for (var player : BridgeCreatures.players()) {
            if (nearest == null || player.distanceToSqr(twin) < nearest.distanceToSqr(twin)) {
                nearest = player;
            }
        }
        float yaw = nearest == null ? 0 : nearest.getYRot(), pitch = nearest == null ? 0 : nearest.getXRot();
        return new org.joml.Quaternionf().rotationYXZ((float) Math.PI - yaw * ((float) Math.PI / 180), -pitch * ((float) Math.PI / 180), 0);
    }

    /** The model of each mod creature type that has one, for the export. */
    static JsonObject describe(List<String> warnings) {
        JsonObject out = new JsonObject();
        for (EntityType<?> type : BuiltInRegistries.ENTITY_TYPE) {
            var id = BuiltInRegistries.ENTITY_TYPE.getKey(type);
            if ("minecraft".equals(id.getNamespace())
                    || !net.minecraft.world.entity.ai.attributes.DefaultAttributes.hasSupplier(type)) {
                continue;
            }
            LivingEntityRenderer<?, ?, ?> renderer = renderer(type);
            if (renderer == null && entityRenderer(type) != null) {
                continue; // drawn face by face, as it draws itself
            }
            if (renderer == null) {
                warnings.add("creature " + id + " has no model Copperbrew can draw");
                continue;
            }
            try {
                JsonObject model = new JsonObject();
                model.add("root", part(renderer.getModel().root()));
                try {
                    model.addProperty("texture", texture(renderer, null));
                } catch (RuntimeException e) {
                    // Its texture depends on the creature (a variant): each pose names it.
                }
                out.add(id.toString(), model);
            } catch (RuntimeException | LinkageError e) {
                warnings.add("creature " + id + "'s model could not be read: " + e);
            }
        }
        return out;
    }

    /** A part as Horizon's {@code ModelPart} reads it from JSON. */
    private static JsonObject part(ModelPart part) {
        JsonObject o = new JsonObject();
        o.addProperty("x", part.x);
        o.addProperty("y", part.y);
        o.addProperty("z", part.z);
        o.addProperty("x_rot", part.xRot);
        o.addProperty("y_rot", part.yRot);
        o.addProperty("z_rot", part.zRot);
        o.addProperty("x_scale", part.xScale);
        o.addProperty("y_scale", part.yScale);
        o.addProperty("z_scale", part.zScale);
        o.addProperty("visible", part.visible);
        o.addProperty("skip_draw", part.skipDraw);
        JsonArray polygons = new JsonArray();
        for (ModelPart.Cube cube : cubes(part)) {
            for (ModelPart.Polygon polygon : cube.polygons) {
                JsonObject p = new JsonObject();
                JsonArray vertices = new JsonArray();
                for (ModelPart.Vertex v : polygon.vertices()) {
                    JsonObject vertex = new JsonObject();
                    JsonArray pos = new JsonArray();
                    pos.add(v.x());
                    pos.add(v.y());
                    pos.add(v.z());
                    vertex.add("pos", pos);
                    vertex.addProperty("u", v.u());
                    vertex.addProperty("v", v.v());
                    vertices.add(vertex);
                }
                p.add("vertices", vertices);
                JsonArray normal = new JsonArray();
                normal.add(polygon.normal().x());
                normal.add(polygon.normal().y());
                normal.add(polygon.normal().z());
                p.add("normal", normal);
                polygons.add(p);
            }
        }
        o.add("polygons", polygons);
        JsonArray children = new JsonArray();
        for (var child : children(part).entrySet()) {
            JsonArray pair = new JsonArray();
            pair.add(child.getKey());
            pair.add(part(child.getValue()));
            children.add(pair);
        }
        o.add("children", children);
        var initial = part.getInitialPose();
        JsonObject pose = new JsonObject();
        pose.addProperty("x", initial.x());
        pose.addProperty("y", initial.y());
        pose.addProperty("z", initial.z());
        pose.addProperty("x_rot", initial.xRot());
        pose.addProperty("y_rot", initial.yRot());
        pose.addProperty("z_rot", initial.zRot());
        pose.addProperty("x_scale", initial.xScale());
        pose.addProperty("y_scale", initial.yScale());
        pose.addProperty("z_scale", initial.zScale());
        o.add("initial_pose", pose);
        return o;
    }

    @SuppressWarnings("unchecked")
    private static List<ModelPart.Cube> cubes(ModelPart part) {
        try {
            Field f = ModelPart.class.getDeclaredField("cubes");
            f.setAccessible(true);
            return (List<ModelPart.Cube>) f.get(part);
        } catch (ReflectiveOperationException e) {
            return List.of();
        }
    }

    /** A part's children by name, in the order of their names (as poses walk them). */
    @SuppressWarnings("unchecked")
    private static Map<String, ModelPart> children(ModelPart part) {
        try {
            Field f = ModelPart.class.getDeclaredField("children");
            f.setAccessible(true);
            return new TreeMap<>((Map<String, ModelPart>) f.get(part));
        } catch (ReflectiveOperationException e) {
            return Map.of();
        }
    }

    /** Its texture as Horizon names a sprite ({@code mymod:entity/golem}), for {@code state}, or the default. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String texture(LivingEntityRenderer renderer, net.minecraft.client.renderer.entity.state.LivingEntityRenderState state) {
        if (state == null) {
            state = (net.minecraft.client.renderer.entity.state.LivingEntityRenderState) renderer.createRenderState();
        }
        String id = renderer.getTextureLocation(state).toString();
        int colon = id.indexOf(':');
        String ns = id.substring(0, colon);
        String path = id.substring(colon + 1);
        if (path.startsWith("textures/")) {
            path = path.substring("textures/".length());
        }
        if (path.endsWith(".png")) {
            path = path.substring(0, path.length() - 4);
        }
        return ns + ":" + path;
    }

    /**
     * How a player's arms turn (right x, y, z, left x, y, z) while standing with {@code stack} in a hand,
     * by the renderer with the mods' changes to it; null where any other item gives the same.
     */
    static JsonArray arms(net.minecraft.world.item.ItemStack stack, boolean off) {
        var player = net.minecraft.client.Minecraft.getInstance().player;
        if (player == null || stack.isEmpty()) {
            return null;
        }
        var hand = off ? net.minecraft.world.InteractionHand.OFF_HAND : net.minecraft.world.InteractionHand.MAIN_HAND;
        var before = player.getItemInHand(hand);
        try {
            player.setItemInHand(hand, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.STICK));
            float[] plain = turned(player);
            player.setItemInHand(hand, stack);
            float[] own = turned(player);
            JsonArray arms = new JsonArray();
            boolean same = true;
            for (int i = 0; i < own.length; i++) {
                same &= Math.abs(own[i] - plain[i]) < 0.001f;
                arms.add(own[i]);
            }
            return same ? null : arms;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        } finally {
            player.setItemInHand(hand, before);
        }
    }

    private static float[] turned(net.minecraft.client.player.LocalPlayer player) throws ReflectiveOperationException {
        var renderer = (net.minecraft.client.renderer.entity.player.AvatarRenderer<net.minecraft.client.player.AbstractClientPlayer>) (Object)
                net.minecraft.client.Minecraft.getInstance().getEntityRenderDispatcher()
                        .getRenderer(new net.minecraft.client.renderer.entity.state.AvatarRenderState()); // by its state: by the player it is a screen's preview
        var state = renderer.createRenderState(player, 1.0f);
        state.ageInTicks = 0; // the arms' slow sway
        var model = renderer.getModel();
        model.setupAnim(state);
        return new float[] {model.rightArm.xRot, model.rightArm.yRot, model.rightArm.zRot, model.leftArm.xRot, model.leftArm.yRot, model.leftArm.zRot};
    }

    /**
     * The twin's model posed by its own renderer for this tick: {@code pose} holds, for each part in
     * the model's order, x, y, z, its three turns, its three scales and 1 or 0 for visible;
     * {@code texture} its texture now, {@code body} the way its body faces. One whose renderer has no
     * single model is drawn face by face ({@link #drawn}).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static void pose(net.minecraft.world.entity.Entity entity, JsonObject out) {
        LivingEntityRenderer renderer = renderer(entity.getType());
        if (renderer == null || !(entity instanceof LivingEntity twin)) {
            drawn(entity, BridgeBlockRenders.drawEntity(entity), out);
            return;
        }
        try {
            var state = (net.minecraft.client.renderer.entity.state.LivingEntityRenderState) renderer.createRenderState(twin, 1.0f);
            var model = renderer.getModel();
            model.resetPose();
            model.setupAnim(state);
            List<Float> numbers = new ArrayList<>();
            walk(model.root(), numbers);
            JsonArray pose = new JsonArray();
            for (float f : numbers) {
                pose.add(Math.round(f * 10000f) / 10000f);
            }
            out.add("pose", pose);
            out.addProperty("texture", texture(renderer, state));
            out.addProperty("body", state.bodyRot);
            JsonArray layers = layers(twin.getType(), renderer, state);
            JsonArray parts = parts(twin);
            if (parts != null) {
                if (layers == null) {
                    layers = new JsonArray();
                }
                layers.addAll(parts);
            }
            if (layers != null) {
                out.add("layers", layers);
            }
        } catch (RuntimeException | LinkageError e) {
            // Its renderer needs what the bridge lacks: the body keeps its last pose. Said once a type.
            if (UNPOSED.add(twin.getType())) {
                System.err.println("Copperbrew: " + BuiltInRegistries.ENTITY_TYPE.getKey(twin.getType())
                        + " cannot be posed by its renderer: " + e);
                StackTraceElement[] trace = e.getStackTrace();
                for (int i = 0; i < Math.min(8, trace.length); i++) {
                    System.err.println("    at " + trace[i]);
                }
            }
        }
    }

    private static Dispatcher dispatcher;

    /**
     * The client's entity renderer dispatcher ({@code Minecraft.getEntityRenderDispatcher()}): the
     * mods' screens ask it for a creature's renderer to show one (an inventory's preview). It has
     * no camera, as Minecraft's has none before a level is drawn, so renderers leave name tags out.
     */
    static synchronized net.minecraft.client.renderer.entity.EntityRenderDispatcher dispatcher()
            throws ReflectiveOperationException {
        if (dispatcher == null) {
            dispatcher = Allocate.instance(Dispatcher.class);
        }
        return dispatcher;
    }

    private static net.minecraft.client.renderer.PlayerSkinRenderCache skins;

    /** Players' skins for the mods' renderers: Minecraft's own default ones, as before a skin is downloaded. */
    static synchronized net.minecraft.client.renderer.PlayerSkinRenderCache skins() throws ReflectiveOperationException {
        if (skins == null) {
            skins = new net.minecraft.client.renderer.PlayerSkinRenderCache(null, Allocate.instance(StandInSkins.class),
                    (net.minecraft.server.players.ProfileResolver) Allocate.nothing(net.minecraft.server.players.ProfileResolver.class));
        }
        return skins;
    }

    /** The client's textures and skins, and what the player's account allows (nothing asked of Mojang). */
    static void pictures(net.minecraft.client.Minecraft client) throws ReflectiveOperationException {
        for (var each : Map.of("textureManager", Allocate.instance(StandInTextures.class), "skinManager", Allocate.instance(StandInSkins.class),
                "playerSkinRenderCache", skins(), "userPropertiesFuture", java.util.concurrent.CompletableFuture.completedFuture(
                        com.mojang.authlib.minecraft.UserApiService.OFFLINE_PROPERTIES)).entrySet()) {
            Field field = net.minecraft.client.Minecraft.class.getDeclaredField(each.getKey());
            field.setAccessible(true);
            field.set(client, each.getValue());
        }
    }

    /** Horizon has the pictures: here none is loaded. */
    // shortcut: those a mod's code makes are not passed on, do as the 1.12.2 engine does when one is seen to be missing
    static final class StandInTextures extends net.minecraft.client.renderer.texture.TextureManager {
        @SuppressWarnings("unused")
        private StandInTextures() {
            super(null);
            throw new AssertionError("allocated, never constructed");
        }

        /** Models ask it for the blocks' atlas. */
        @Override
        public net.minecraft.client.renderer.texture.AbstractTexture getTexture(net.minecraft.resources.Identifier id) {
            return BridgeAtlas.atlas(id);
        }

        @Override
        public void registerAndLoad(net.minecraft.resources.Identifier id, net.minecraft.client.renderer.texture.ReloadableTexture texture) {
        }

        @Override
        public void register(net.minecraft.resources.Identifier id, net.minecraft.client.renderer.texture.AbstractTexture texture) {
        }

        @Override
        public void release(net.minecraft.resources.Identifier id) {
        }
    }

    static final class StandInSkins extends net.minecraft.client.resources.SkinManager {
        @SuppressWarnings("unused")
        private StandInSkins() {
            super(null, null, null, null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public java.util.concurrent.CompletableFuture<java.util.Optional<net.minecraft.world.entity.player.PlayerSkin>> get(
                com.mojang.authlib.GameProfile of) {
            return java.util.concurrent.CompletableFuture.completedFuture(java.util.Optional.empty());
        }
    }

    private static StandInModels models;

    /**
     * The client's model manager ({@code Minecraft.getModelManager()}), as far as the mods' code
     * reads it: the fluids' models (their still and flowing sprites, which tanks and gauges draw),
     * baked as Minecraft bakes them, with the mods' own (NeoForge's {@code RegisterFluidModelsEvent}).
     */
    static synchronized net.minecraft.client.resources.model.ModelManager modelManager() throws ReflectiveOperationException {
        if (models == null) {
            models = Allocate.instance(StandInModels.class);
            try {
                Field standalone = net.minecraft.client.resources.model.ModelManager.class.getDeclaredField("bakedStandaloneModels");
                standalone.setAccessible(true);
                standalone.set(models, standalone.getType().getConstructor(Map.class).newInstance(new BridgeItemModels.Standalone()));
            } catch (NoSuchFieldException absent) {
                // NeoForge's, for models that belong to no block or item.
            }
        }
        return models;
    }

    static final class StandInModels extends net.minecraft.client.resources.model.ModelManager {
        private net.minecraft.client.renderer.block.FluidStateModelSet fluids;

        @SuppressWarnings("unused")
        private StandInModels() {
            super(null, null, null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public net.minecraft.client.renderer.item.ItemModel getItemModel(net.minecraft.resources.Identifier id) {
            return BridgeItemModels.model(id);
        }

        @Override
        public net.minecraft.client.renderer.item.ClientItem.Properties getItemProperties(net.minecraft.resources.Identifier id) {
            return BridgeItemModels.properties(id);
        }

        private BridgeBakedModels.BlockModels blocks;
        private net.minecraft.client.renderer.block.BlockModelSet placed;

        @Override
        public synchronized net.minecraft.client.renderer.block.BlockStateModelSet getBlockStateModelSet() {
            if (blocks == null) {
                blocks = new BridgeBakedModels.BlockModels();
            }
            return blocks;
        }

        @Override
        public synchronized net.minecraft.client.renderer.block.BlockModelSet getBlockModelSet() {
            if (placed == null) {
                placed = new net.minecraft.client.renderer.block.BlockModelSet(getBlockStateModelSet(), Map.of(),
                        net.minecraft.client.Minecraft.getInstance().getBlockColors());
            }
            return placed;
        }

        @Override
        public synchronized net.minecraft.client.renderer.block.FluidStateModelSet getFluidStateModelSet() {
            if (fluids == null) {
                try {
                    var baker = Allocate.instance(StandInBaker.class);
                    var byFluid = net.minecraft.client.renderer.block.FluidStateModelSet.bake(baker);
                    var missing = byFluid.get(net.minecraft.world.level.material.Fluids.WATER);
                    fluids = new net.minecraft.client.renderer.block.FluidStateModelSet(byFluid, missing);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    System.err.println("Copperbrew: the fluids' models were not baked: " + e);
                    throw new IllegalStateException(e);
                }
            }
            return fluids;
        }
    }

    /** Bakes a material as the stand-in atlas's sprite of its texture (nothing is stitched). */
    static final class StandInBaker extends net.minecraft.client.resources.model.sprite.MaterialBaker {
        @SuppressWarnings("unused")
        private StandInBaker() {
            super(null, null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public net.minecraft.client.resources.model.sprite.Material.Baked get(
                net.minecraft.client.resources.model.sprite.Material material, net.minecraft.client.resources.model.ModelDebugName name) {
            return new net.minecraft.client.resources.model.sprite.Material.Baked(
                    BridgeAtlas.sprite(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS, material.sprite()),
                    material.forceTranslucent());
        }

        /** A texture slot no model fills: the missing sprite, as the game's baker answers (nothing is listed). */
        @Override
        public net.minecraft.client.resources.model.sprite.Material.Baked reportMissingReference(String slot,
                net.minecraft.client.resources.model.ModelDebugName name) {
            return new net.minecraft.client.resources.model.sprite.Material.Baked(
                    BridgeAtlas.sprite(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS,
                            net.minecraft.resources.Identifier.withDefaultNamespace("missingno")), false);
        }
    }

    static final class Dispatcher extends net.minecraft.client.renderer.entity.EntityRenderDispatcher {
        @SuppressWarnings("unused")
        private Dispatcher() {
            super(null, null, null, null, null, null, null, null, null, null, null);
            throw new AssertionError("allocated, never constructed");
        }

        /** Mods' renderers that draw something else than their own creature: as a player, or as another mod's. */
        @Override
        @SuppressWarnings("unchecked")
        public <S extends net.minecraft.client.renderer.entity.state.EntityRenderState> net.minecraft.client.renderer.entity.EntityRenderer<?, ? super S> getRenderer(S state) {
            Object renderer = state instanceof net.minecraft.client.renderer.entity.state.AvatarRenderState player ? getRenderer(player)
                    : entityRenderer(state.entityType);
            try {
                return (net.minecraft.client.renderer.entity.EntityRenderer<?, ? super S>) (renderer != null ? renderer
                        : new net.minecraft.client.renderer.entity.NoopRenderer<>(context()));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public net.minecraft.client.renderer.entity.player.AvatarRenderer<?> getRenderer(net.minecraft.client.renderer.entity.state.AvatarRenderState state) {
            try {
                Field players = net.minecraft.client.renderer.entity.EntityRenderDispatcher.class.getDeclaredField("playerRenderers");
                players.setAccessible(true);
                if (players.get(this) == null) {
                    players.set(this, net.minecraft.client.renderer.entity.EntityRenderers.createAvatarRenderers(context()));
                }
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            return super.getRenderer(state);
        }

        /** A creature's renderer for one that shows another creature, or a screen's preview: without its light and shadow. */
        @Override
        @SuppressWarnings("unchecked")
        public <T extends net.minecraft.world.entity.Entity> net.minecraft.client.renderer.entity.EntityRenderer<? super T, ?> getRenderer(T entity) {
            try {
                Preview preview = Allocate.instance(Preview.class);
                preview.of = renderer(entity.getType());
                return (net.minecraft.client.renderer.entity.EntityRenderer<? super T, ?>) (Object) preview;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static final class Preview extends net.minecraft.client.renderer.entity.EntityRenderer<
            net.minecraft.world.entity.Entity, net.minecraft.client.renderer.entity.state.EntityRenderState> {
        net.minecraft.client.renderer.entity.EntityRenderer<?, ?> of;

        @SuppressWarnings("unused")
        private Preview() {
            super(null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public net.minecraft.client.renderer.entity.state.EntityRenderState createRenderState() {
            return of != null ? of.createRenderState() : new net.minecraft.client.renderer.entity.state.EntityRenderState();
        }

        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public void extractRenderState(net.minecraft.world.entity.Entity entity,
                net.minecraft.client.renderer.entity.state.EntityRenderState state, float partialTick) {
            state.entityType = entity.getType();
            if (of != null) {
                try {
                    ((net.minecraft.client.renderer.entity.EntityRenderer) of).extractRenderState(entity, state, partialTick);
                } catch (RuntimeException | LinkageError e) {
                    note(entity.getType() + " is shown as it stands: " + e);
                }
            }
        }

        @Override
        protected void finalizeRenderState(net.minecraft.world.entity.Entity entity,
                net.minecraft.client.renderer.entity.state.EntityRenderState state) {
        }
    }

    private static final java.util.Set<EntityType<?>> UNPOSED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Layer models whose shape was sent already ({@code type#layer#n}). */
    private static final java.util.Set<String> SHAPES_SENT = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Layers that failed, said once each. */
    private static final java.util.Set<String> LAYERS_FAILED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<List<String>> LAYER_CALLS = ThreadLocal.withInitial(ArrayList::new);

    /**
     * What the renderer's layers draw over the body this tick (a sheep's wool, a saddle, glowing
     * eyes), each layer run by its own code into a collector that records the models it submits:
     * {@code key} ({@code type#layer#n}), the model's pose in the body's order of parts,
     * {@code texture}, {@code tint} (ARGB), and {@code shape} (the model, as the export writes one)
     * the first time a key is seen. Null when the renderer has no layers.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static JsonArray layers(EntityType<?> type, LivingEntityRenderer renderer,
            net.minecraft.client.renderer.entity.state.LivingEntityRenderState state) {
        List<net.minecraft.client.renderer.entity.layers.RenderLayer> list;
        try {
            Field field = LivingEntityRenderer.class.getDeclaredField("layers");
            field.setAccessible(true);
            list = (List<net.minecraft.client.renderer.entity.layers.RenderLayer>) field.get(renderer);
        } catch (ReflectiveOperationException e) {
            return null;
        }
        if (list == null || list.isEmpty()) {
            return null;
        }
        String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(type).toString();
        JsonArray out = new JsonArray();
        for (int i = 0; i < list.size(); i++) {
            var layer = list.get(i);
            String prefix = typeId + "#" + i + "#";
            int[] count = {0};
            var collector = layerCollector((model, modelState, pose, texture, tint) -> {
                String key = prefix + count[0]++;
                model.setupAnim(modelState);
                List<Float> numbers = new ArrayList<>();
                walk(model.root(), numbers);
                JsonObject drawn = new JsonObject();
                drawn.addProperty("key", key);
                JsonArray poseNumbers = new JsonArray();
                for (float f : numbers) {
                    poseNumbers.add(Math.round(f * 10000f) / 10000f);
                }
                drawn.add("pose", poseNumbers);
                drawn.addProperty("texture", texture);
                drawn.addProperty("tint", tint);
                var m = pose.last().pose();
                if (!m.equals(new org.joml.Matrix4f(), 1e-5f)) {
                    drawn.add("transform", BridgeBlockRenders.poseParts(m));
                }
                if (SHAPES_SENT.add(key)) {
                    drawn.add("shape", part(model.root()));
                }
                out.add(drawn);
            });
            try {
                layer.submit(new com.mojang.blaze3d.vertex.PoseStack(), collector, 0xF000F0, state, state.yRot, state.xRot);
                LAYER_CALLS.get().clear();
            } catch (RuntimeException | LinkageError e) {
                if (LAYERS_FAILED.add(prefix)) {
                    note("layer " + layer.getClass().getName() + " of " + typeId + " not drawn: " + e);
                }
            }
        }
        return out;
    }

    /**
     * One-time findings about drawing (a layer's first models, a multi-part creature's parts),
     * sent to Horizon's log with the creatures' next tick ({@link BridgeCreatures}).
     */
    static final java.util.concurrent.ConcurrentLinkedQueue<String> NOTES = new java.util.concurrent.ConcurrentLinkedQueue<>();

    static void note(String what) {
        System.err.println("Copperbrew: " + what);
        NOTES.add(what);
    }

    private static java.lang.reflect.Method multipart;
    private static boolean noMultipart;
    private static final java.util.Set<String> PARTS_FAILED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** NeoForge's {@code isMultipartEntity()} for the twin, false where there is none (Fabric). */
    private static boolean isMultipart(net.minecraft.world.entity.Entity twin) {
        if (noMultipart) {
            return false;
        }
        try {
            if (multipart == null) {
                multipart = net.minecraft.world.entity.Entity.class.getMethod("isMultipartEntity");
            }
            return (boolean) multipart.invoke(twin);
        } catch (NoSuchMethodException e) {
            noMultipart = true;
            return false;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    /** A frustum that sees everything: the bridge records what a mod draws, Horizon culls. */
    static final class SeeAll extends net.minecraft.client.renderer.culling.Frustum {
        @SuppressWarnings("unused")
        private SeeAll() {
            super((net.minecraft.client.renderer.culling.Frustum) null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public boolean isVisible(net.minecraft.world.phys.AABB box) {
            return true;
        }

        @Override
        public boolean pointInFrustum(double x, double y, double z) {
            return true;
        }
    }

    /**
     * What a multi-part creature's mod draws for its parts (a Naga's segments, a Hydra's heads and
     * necks): NeoForge's level drawing events, {@code ExtractLevelRenderStateEvent} then
     * {@code SubmitCustomGeometryEvent}, posted with only this twin in the client's entity list and
     * the camera at the twin, recording the models submitted as {@link #layers} does. Each is
     * marked {@code world}: its move is from the twin's place, not the body's frame. Null for a
     * creature that is not multi-part, or with no NeoForge.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static JsonArray parts(LivingEntity twin) {
        if (!isMultipart(twin)) {
            return null;
        }
        String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(twin.getType()).toString();
        JsonArray out = new JsonArray();
        String prefix = typeId + "#parts#";
        int[] count = {0};
        var collector = layerCollector((model, modelState, pose, texture, tint) -> {
            String key = prefix + count[0]++;
            model.setupAnim(modelState);
            List<Float> numbers = new ArrayList<>();
            walk(model.root(), numbers);
            JsonObject drawn = new JsonObject();
            drawn.addProperty("key", key);
            JsonArray poseNumbers = new JsonArray();
            for (float f : numbers) {
                poseNumbers.add(Math.round(f * 10000f) / 10000f);
            }
            drawn.add("pose", poseNumbers);
            drawn.addProperty("texture", texture);
            drawn.addProperty("tint", tint);
            drawn.add("transform", BridgeBlockRenders.poseParts(pose.last().pose()));
            drawn.addProperty("world", true);
            if (SHAPES_SENT.add(key)) {
                drawn.add("shape", part(model.root()));
            }
            out.add(drawn);
        });
        var before = BridgeClient.StandInLevel.rendering;
        try {
            var at = twin.position();
            var camera = Allocate.instance(net.minecraft.client.Camera.class);
            Field position = net.minecraft.client.Camera.class.getDeclaredField("position");
            position.setAccessible(true);
            position.set(camera, at);
            var frustum = Allocate.instance(SeeAll.class);
            var levelState = new net.minecraft.client.renderer.state.level.LevelRenderState();
            levelState.cameraRenderState.pos = at;
            var level = net.minecraft.client.Minecraft.getInstance().level;
            BridgeClient.StandInLevel.rendering = List.of(twin);
            Object bus = Class.forName("net.neoforged.neoforge.common.NeoForge").getField("EVENT_BUS").get(null);
            var post = bus.getClass().getMethod("post", Class.forName("net.neoforged.bus.api.Event"));
            Class<?> extract = Class.forName("net.neoforged.neoforge.client.event.ExtractLevelRenderStateEvent");
            post.invoke(bus, extract.getConstructors()[0].newInstance(null, levelState, null, level, camera, frustum,
                    net.minecraft.client.DeltaTracker.ONE));
            Class<?> submit = Class.forName("net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent");
            post.invoke(bus, submit.getConstructors()[0].newInstance(levelState, collector,
                    new com.mojang.blaze3d.vertex.PoseStack(), List.of()));
        } catch (ClassNotFoundException notNeoForge) {
            noMultipart = true;
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Throwable why = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
            if (PARTS_FAILED.add(typeId)) {
                StringBuilder where = new StringBuilder();
                StackTraceElement[] trace = why.getStackTrace();
                for (int i = 0; i < Math.min(8, trace.length); i++) {
                    where.append("\n    at ").append(trace[i]);
                }
                note(typeId + "'s parts not drawn: " + why + where);
            }
        } finally {
            BridgeClient.StandInLevel.rendering = before;
        }
        return out;
    }

    interface LayerModel {
        void drawn(net.minecraft.client.model.Model model, Object state, com.mojang.blaze3d.vertex.PoseStack pose, String texture, int tint);
    }

    /**
     * A collector that hands each model submitted ({@code submitModel}, in the form every other
     * form comes to) to {@code sink}, with its texture as Horizon names a sprite; the rest is left
     * out.
     */
    private static net.minecraft.client.renderer.SubmitNodeCollector layerCollector(LayerModel sink) {
        java.lang.reflect.InvocationHandler handler = (proxy, method, args) -> {
            LAYER_CALLS.get().add(method.getName());
            switch (method.getName()) {
                case "order" -> {
                    return proxy;
                }
                case "hashCode" -> {
                    return System.identityHashCode(proxy);
                }
                case "equals" -> {
                    return proxy == args[0];
                }
                case "toString" -> {
                    return "Copperbrew's layer collector";
                }
                default -> {
                    if (method.isDefault()) {
                        return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    if (method.getName().equals("submitModel") && args.length >= 7
                            && args[0] instanceof net.minecraft.client.model.Model model
                            && args[2] instanceof com.mojang.blaze3d.vertex.PoseStack pose
                            && args[3] instanceof net.minecraft.client.renderer.rendertype.RenderType type) {
                        String texture = textureOf(type);
                        if (texture != null) {
                            sink.drawn(model, args[1], pose, texture, (Integer) args[6]);
                        }
                    }
                    return null;
                }
            }
        };
        return (net.minecraft.client.renderer.SubmitNodeCollector) java.lang.reflect.Proxy.newProxyInstance(
                net.minecraft.client.renderer.SubmitNodeCollector.class.getClassLoader(),
                new Class<?>[] {net.minecraft.client.renderer.SubmitNodeCollector.class}, handler);
    }

    /** A render type's main texture (its {@code Sampler0}) as Horizon names a sprite, or null. */
    @SuppressWarnings("unchecked")
    static String textureOf(net.minecraft.client.renderer.rendertype.RenderType type) {
        try {
            Field state = net.minecraft.client.renderer.rendertype.RenderType.class.getDeclaredField("state");
            state.setAccessible(true);
            Object setup = state.get(type);
            Field textures = setup.getClass().getDeclaredField("textures");
            textures.setAccessible(true);
            var map = (Map<String, Object>) textures.get(setup);
            Object binding = map.get("Sampler0");
            if (binding == null && !map.isEmpty()) {
                binding = map.values().iterator().next();
            }
            if (binding == null) {
                return null;
            }
            var read = binding.getClass().getMethod("location");
            read.setAccessible(true); // the binding's record class is not public
            var location = (net.minecraft.resources.Identifier) read.invoke(binding);
            String path = location.getPath();
            if (path.startsWith("textures/")) {
                path = path.substring("textures/".length());
            }
            if (path.endsWith(".png")) {
                path = path.substring(0, path.length() - 4);
            }
            return location.getNamespace() + ":" + path;
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (LAYERS_FAILED.add("texture of " + type)) {
                System.err.println("Copperbrew: no texture read from " + type + ": " + e);
            }
            return null;
        }
    }

    private static void walk(ModelPart part, List<Float> out) {
        out.add(part.x);
        out.add(part.y);
        out.add(part.z);
        out.add(part.xRot);
        out.add(part.yRot);
        out.add(part.zRot);
        out.add(part.xScale);
        out.add(part.yScale);
        out.add(part.zScale);
        out.add(part.visible ? 1f : 0f);
        for (ModelPart child : children(part).values()) {
            walk(child, out);
        }
    }
}
