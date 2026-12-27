package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.Reader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * Models whose shape a mod's own code makes (a block state model type, a model loader, an item
 * model type), which Horizon cannot run: each is baked here with Minecraft's own baker, once, at
 * the export, and its faces are written down. The pack makes them models of the bridge's loader
 * {@code copperbrew_bridge:baked}, which answers those faces.
 *
 * <p>shortcut: a model is what it is with nothing around it and nothing in it (glass that joins
 * its neighbours, a dyed backpack, a tank's fluid do not change it), draw those from the live
 * world when a mod needs it.
 */
final class BridgeBakedModels {
    private final List<String> warnings;
    private final JsonArray models = new JsonArray();
    private final Map<JsonObject, Integer> known = new HashMap<>();
    private final BridgeResources assets = new BridgeResources("assets");
    private final BridgeJoined joined = new BridgeJoined(assets);
    private final Map<Block, Boolean> joins = new HashMap<>();
    private final Map<Identifier, Boolean> modelsOwn = new HashMap<>();

    private BridgeBakedModels(List<String> warnings) {
        this.warnings = warnings;
    }

    /** {@code {"models":[..], "blocks":{block:{"prop=value,..":model}}, "items":{item:{"model","tints","display"}}}}. */
    static JsonObject describe(Set<String> namespaces, List<String> warnings) {
        BridgeBakedModels self = new BridgeBakedModels(warnings);
        JsonObject blocks = new JsonObject();
        JsonObject items = new JsonObject();
        var states = BridgeItemModels.blockStates();
        for (Block block : BuiltInRegistries.BLOCK) {
            Identifier id = BuiltInRegistries.BLOCK.getKey(block);
            if (namespaces.contains(id.getNamespace()) && self.own(id.withPath("blockstates/" + id.getPath() + ".json"))) {
                self.guarded("block " + id, () -> blocks.add(id.toString(), self.block(block, states.models())));
            }
            if (namespaces.contains(id.getNamespace()) && block instanceof net.minecraft.world.level.block.LiquidBlock) {
                self.guarded("fluid " + id, () -> {
                    JsonObject looks = new JsonObject();
                    for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                        JsonObject look = BridgeFluids.model(state);
                        if (look != null) {
                            looks.addProperty(name(state), self.numbered(look));
                        }
                    }
                    if (!looks.entrySet().isEmpty()) {
                        blocks.add(id.toString(), looks);
                    }
                });
            }
        }
        for (var item : BuiltInRegistries.ITEM) {
            Identifier id = BuiltInRegistries.ITEM.getKey(item);
            if (namespaces.contains(id.getNamespace()) && self.own(id.withPath("items/" + id.getPath() + ".json"))) {
                self.guarded("item " + id, () -> {
                    JsonObject baked = self.item(item.getDefaultInstance());
                    if (baked == null && HorizonExport.SHOWN.containsKey(item)) {
                        baked = self.item(HorizonExport.SHOWN.get(item));
                    }
                    if (baked != null) {
                        items.add(id.toString(), baked);
                    }
                });
            }
        }
        JsonObject out = new JsonObject();
        out.add("models", self.models);
        out.add("blocks", blocks);
        out.add("items", items);
        out.add("joined", self.joined.looks);
        return out;
    }

    /** Of a block that has not joined in any of the few states tried, the others are not asked. */
    private void joined(BlockState state, Faces faces, BridgeJoined.Baker baker) {
        Block block = state.getBlock();
        try {
            if (!joins.containsKey(block)) {
                joins.put(block, BridgeJoined.joins(block.getStateDefinition().getPossibleStates(), baker));
            }
            if (joins.get(block)) {
                joined.join(state, faces.textures, faces.quads, baker);
            }
        } catch (ReflectiveOperationException | java.io.IOException | RuntimeException | LinkageError e) {
            joins.put(block, false);
            warnings.add("block " + BuiltInRegistries.BLOCK.getKey(block) + ": how it joins its neighbours is left out: "
                    + (e.getCause() == null ? e : e.getCause()));
        }
    }

    private interface Work {
        void run() throws ReflectiveOperationException;
    }

    /** One mod's model that fails leaves the others. */
    private void guarded(String what, Work work) {
        try {
            work.run();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Throwable cause = e;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            StackTraceElement[] trace = cause.getStackTrace();
            warnings.add(what + ": its model was not baked: " + cause + (trace.length > 0 ? " at " + trace[0] : ""));
        }
    }

    // --- which ---

    /** Whether the file, or a model it names, has a type or loader Horizon does not know. */
    private boolean own(Identifier file) {
        Boolean known = modelsOwn.putIfAbsent(file, false); // false while it is read: models may name each other
        if (known != null) {
            return known;
        }
        var resource = assets.getResource(file);
        if (resource.isEmpty()) { // none in the jars: the mod's code makes it, if anything does
            boolean made = !file.getNamespace().equals("minecraft");
            modelsOwn.put(file, made);
            return made;
        }
        boolean own;
        try (Reader reader = resource.get().openAsReader()) {
            own = own(JsonParser.parseReader(reader));
        } catch (java.io.IOException | RuntimeException e) {
            own = false;
        }
        modelsOwn.put(file, own);
        return own;
    }

    private boolean own(JsonElement json) {
        if (json.isJsonArray()) {
            for (JsonElement e : json.getAsJsonArray()) {
                if (own(e)) {
                    return true;
                }
            }
        }
        if (!json.isJsonObject()) {
            return false;
        }
        for (var e : json.getAsJsonObject().entrySet()) {
            if (e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isString()) {
                String value = e.getValue().getAsString();
                switch (e.getKey()) {
                    case "type", "fabric:type", "loader", "property", "component" -> {
                        // Horizon's own special models know vanilla's pictures only (a chest's, a head's).
                        if (value.equals("minecraft:special") || value.contains(":") && !value.startsWith("minecraft:") && !HORIZON_LOADERS.contains(value)) {
                            return true;
                        }
                    }
                    case "model", "parent", "base" -> {
                        Identifier model = Identifier.tryParse(value);
                        if (model != null && !model.getNamespace().equals("minecraft")
                                && own(model.withPath("models/" + model.getPath() + ".json"))) {
                            return true;
                        }
                    }
                    default -> { }
                }
            } else if (own(e.getValue()) || (e.getKey().equals("from") || e.getKey().equals("to")) && beyond(e.getValue())) {
                return true;
            }
        }
        return false;
    }

    /** An element's corner Horizon refuses a model for; some mods lift that limit of Minecraft's. */
    private static boolean beyond(JsonElement corner) {
        if (corner.isJsonArray()) {
            for (JsonElement v : corner.getAsJsonArray()) {
                if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber() && (v.getAsFloat() < -16 || v.getAsFloat() > 32)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The model loaders Horizon has. {@code neoforge:composite} is also a block state type, which it has not. */
    private static final Set<String> HORIZON_LOADERS = Set.of("neoforge:obj", "neoforge:empty");

    // --- blocks ---

    private JsonObject block(Block block, Map<BlockState, BlockStateModel.UnbakedRoot> unbaked) throws ReflectiveOperationException {
        JsonObject out = new JsonObject();
        for (BlockState state : block.getStateDefinition().getPossibleStates()) {
            BlockStateModel.UnbakedRoot root = unbaked.get(state);
            if (root == null) {
                throw new IllegalStateException("no model for " + state);
            }
            BlockStateModel model = root.bake(state, BridgeItemModels.baker());
            Faces faces = new Faces();
            boolean ambientOcclusion = collect(model, BlockAndTintGetter.EMPTY, BlockPos.ZERO, state,
                    (quad, side) -> faces.add(quad, side, quad.materialInfo().tintIndex(), null));
            joined(state, faces, (which, around, only, textures, quads) -> {
                Faces there = new Faces(textures, quads);
                collect(which == state ? model : unbaked.get(which).bake(which, BridgeItemModels.baker()), around, BlockPos.ZERO, which, (quad, side) -> there.add(quad, side, quad.materialInfo().tintIndex(), null));
            });
            out.addProperty(name(state), model(faces, model.particleMaterial().sprite().contents().name(), ambientOcclusion, null));
        }
        return out;
    }

    /**
     * The model's faces, through the loader's own form of the call where there is one (a model made
     * for it may answer nothing to Minecraft's). Whether it has ambient occlusion.
     */
    static boolean collect(BlockStateModel model, BlockAndTintGetter level, BlockPos pos, BlockState state,
            java.util.function.BiConsumer<BakedQuad, Direction> faces) throws ReflectiveOperationException {
        RandomSource random = RandomSource.create(42);
        Method fabric = method(BlockStateModel.class, "emitQuads", 6);
        if (fabric != null) {
            String api = "net.fabricmc.fabric.api.client.renderer.v1.";
            Object mesh = method(Class.forName(api + "Renderer"), "mutableMesh", 0)
                    .invoke(method(Class.forName(api + "Renderer"), "get", 0).invoke(null));
            Class<?> meshType = Class.forName(api + "mesh.MutableMesh");
            Class<?> quadType = Class.forName(api + "mesh.QuadView");
            fabric.invoke(model, method(meshType, "emitter", 0).invoke(mesh), level, pos, state, random,
                    (java.util.function.Predicate<Direction>) side -> false);
            Method u = method(quadType, "u", 1);
            Method cull = method(quadType, "cullFace", 0);
            Method bake = method(quadType, "toBakedQuad", 1);
            method(meshType, "forEach", 1).invoke(mesh, (java.util.function.Consumer<Object>) quad -> {
                try {
                    float middle = ((float) u.invoke(quad, 0) + (float) u.invoke(quad, 1) + (float) u.invoke(quad, 2) + (float) u.invoke(quad, 3)) / 4;
                    var sprite = BridgeAtlas.spriteAt(middle);
                    if (sprite != null) {
                        BakedQuad baked = (BakedQuad) bake.invoke(quad, sprite);
                        faces.accept(baked, (Direction) cull.invoke(quad));
                    }
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            });
            return true;
        }
        List<BlockStateModelPart> parts = new ArrayList<>();
        Method neoForge = method(BlockStateModel.class, "collectParts", 5);
        if (neoForge != null) {
            neoForge.invoke(model, level, pos, state, random, parts);
        } else {
            model.collectParts(random, parts);
        }
        for (BlockStateModelPart part : parts) {
            part.getQuads(null).forEach(q -> faces.accept(q, null));
            for (Direction side : Direction.values()) {
                part.getQuads(side).forEach(q -> faces.accept(q, side));
            }
        }
        return parts.isEmpty() || parts.getFirst().useAmbientOcclusion();
    }

    /** {@code ModelManager.getBlockStateModelSet}: every block's models, baked when first asked for. */
    static final class BlockModels extends net.minecraft.client.renderer.block.BlockStateModelSet {
        private final Map<BlockState, BlockStateModel> baked = new java.util.concurrent.ConcurrentHashMap<>();

        BlockModels() {
            super(Map.of(), (BlockStateModel) Allocate.nothing(BlockStateModel.class));
        }

        @Override
        public BlockStateModel get(BlockState state) {
            BlockStateModel known = baked.get(state);
            if (known == null) {
                known = missingModel();
                try {
                    var root = BridgeItemModels.blockStates().models().get(state);
                    if (root != null) {
                        known = root.bake(state, BridgeItemModels.baker());
                    }
                } catch (RuntimeException | LinkageError e) {
                    System.err.println("Copperbrew: the model of " + state + " was not baked: " + e);
                }
                baked.put(state, known);
            }
            return known;
        }
    }

    private static Method method(Class<?> owner, String name, int parameters) {
        for (Method m : owner.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == parameters) {
                return m;
            }
        }
        return null;
    }

    /** The state's variant key in a block state file: every property, {@code ""} for a block with none. */
    private static String name(BlockState state) {
        List<String> parts = new ArrayList<>();
        for (Property<?> property : state.getProperties()) {
            parts.add(property.getName() + "=" + value(state, property));
        }
        return String.join(",", parts);
    }

    private static <T extends Comparable<T>> String value(BlockState state, Property<T> property) {
        return property.getName(state.getValue(property));
    }

    // --- items ---

    /** Quads an item draws at once, with the tints they name and where they stand. */
    private record Drawn(net.minecraft.client.resources.model.geometry.ItemQuads quads, int[] tints, org.joml.Matrix4f moved) {
    }

    /** What one layer draws; what its special renderer's code draws beside item quads goes into {@code ops}. Null if that is no faces. */
    @SuppressWarnings("unchecked")
    private static List<Drawn> drawn(Object layer, JsonArray ops) throws ReflectiveOperationException {
        var moved = (org.joml.Matrix4f) layerField("localTransform").get(layer);
        var special = (net.minecraft.client.renderer.special.SpecialModelRenderer<Object>) layerField("specialRenderer").get(layer);
        List<Drawn> out = new ArrayList<>();
        if (special == null) {
            var quads = (net.minecraft.client.resources.model.geometry.ItemQuads) layerField("quads").get(layer);
            var tints = (it.unimi.dsi.fastutil.ints.IntList) layerField("tintLayers").get(layer);
            if (quads != null) {
                out.add(new Drawn(quads, tints == null ? new int[0] : tints.toIntArray(), moved));
            }
            return out;
        }
        var beside = BridgeBlockRenders.collector(ops);
        var type = net.minecraft.client.renderer.SubmitNodeCollector.class;
        var collector = (net.minecraft.client.renderer.SubmitNodeCollector) java.lang.reflect.Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "order" -> {
                            return proxy;
                        }
                        case "submitItem" -> out.add(new Drawn((net.minecraft.client.resources.model.geometry.ItemQuads) args[6],
                                args[5] == null ? new int[0] : (int[]) args[5],
                                new org.joml.Matrix4f(((com.mojang.blaze3d.vertex.PoseStack) args[0]).last().pose())));
                        default -> {
                            return method.invoke(beside, args);
                        }
                    }
                    return null;
                });
        var pose = new com.mojang.blaze3d.vertex.PoseStack();
        pose.last().pose().mul(moved);
        special.submit(layerField("argumentForSpecialRendering").get(layer), pose, collector,
                0xF000F0, net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY, false, 0);
        for (JsonElement op : ops) {
            if (!op.getAsJsonObject().get("t").getAsString().equals("quads")) {
                return null;
            }
        }
        return out;
    }

    /** The item's model; a flat one is drawn live ({@link BridgeItemModels#layers}) where its sprites are enough. Null if it is not made of faces. */
    private JsonObject item(ItemStack stack) throws ReflectiveOperationException {
        Faces faces = new Faces();
        JsonArray tints = new JsonArray();
        JsonObject display = new JsonObject();
        Identifier particle = null;
        boolean special = false;
        Object[] layers = BridgeItemModels.resolve(stack, ItemDisplayContext.GUI);
        for (Object layer : layers) {
            JsonArray ops = new JsonArray();
            List<Drawn> all = drawn(layer, ops);
            if (all == null) {
                return null;
            }
            for (JsonElement one : ops) {
                JsonObject op = one.getAsJsonObject();
                int colour = op.get("tint").getAsInt() | 0xFF000000;
                if (colour != -1) {
                    tints.add(colour);
                }
                faces.add(op.get("sprite").getAsString(), colour == -1 ? -1 : tints.size() - 1, op.getAsJsonArray("v"));
                particle = Identifier.parse(op.get("sprite").getAsString());
                special = true;
            }
            for (Drawn drawn : all) {
                int base = tints.size();
                for (int tint : drawn.tints) {
                    tints.add(tint);
                }
                for (BakedQuad quad : drawn.quads.all()) {
                    int tint = quad.materialInfo().tintIndex();
                    faces.add(quad, null, tint >= 0 && tint < drawn.tints.length ? base + tint : -1, drawn.moved);
                    particle = quad.materialInfo().sprite().contents().name();
                }
            }
        }
        if (particle == null) {
            return null;
        }
        boolean blockLight = layerField("usesBlockLight").getBoolean(layers[0]);
        for (ItemDisplayContext context : ItemDisplayContext.values()) {
            if (context == ItemDisplayContext.NONE) {
                continue;
            }
            Object[] there = BridgeItemModels.resolve(stack, context);
            if (there.length > 0) {
                var t = (net.minecraft.client.resources.model.cuboid.ItemTransform) layerField("itemTransform").get(there[0]);
                JsonObject transform = new JsonObject();
                transform.add("rotation", vector(t.rotation(), 1));
                transform.add("translation", vector(t.translation(), 16)); // in pixels in the file
                transform.add("scale", vector(t.scale(), 1));
                display.add(context.getSerializedName(), transform);
            }
        }
        JsonObject extra = new JsonObject();
        extra.add("display", display);
        extra.addProperty("gui_light", blockLight ? "side" : "front");
        JsonObject out = new JsonObject();
        out.addProperty("model", model(faces, particle, true, extra));
        out.add("tints", tints);
        out.addProperty("flat", !special && faces.flat());
        return out;
    }

    private static Field layerField(String name) throws NoSuchFieldException {
        return BridgeItemModels.field(ItemStackRenderState.LayerRenderState.class, name);
    }

    private static JsonArray vector(org.joml.Vector3fc v, float by) {
        JsonArray out = new JsonArray();
        out.add(round(v.x() * by));
        out.add(round(v.y() * by));
        out.add(round(v.z() * by));
        return out;
    }

    // --- faces ---

    private static float round(float value) {
        return Math.round(value * 1e5f) / 1e5f;
    }

    /** A model's faces: {@code [texture, side or null, tint, shaded, 12 corner coordinates, 8 texture coordinates]}. */
    private static final class Faces {
        final JsonObject textures;
        final JsonArray quads;
        private final Map<Identifier, String> keys = new HashMap<>();
        private float near = Float.MAX_VALUE;
        private float far = -Float.MAX_VALUE;

        Faces() {
            this(new JsonObject(), new JsonArray());
        }

        Faces(JsonObject textures, JsonArray quads) {
            this.textures = textures;
            this.quads = quads;
        }

        void add(BakedQuad quad, Direction side, int tint, org.joml.Matrix4f moved) {
            var info = quad.materialInfo();
            float middle = 0;
            for (int i = 0; i < 4; i++) {
                middle += net.minecraft.client.model.geom.builders.UVPair.unpackU(quad.packedUV(i)) / 4;
            }
            // Connected-texture code moves the coordinates to another picture and leaves the face its old sprite.
            var there = middle < info.sprite().getU0() || middle > info.sprite().getU1() ? BridgeAtlas.spriteAt(middle) : null;
            var sprite = there == null ? info.sprite() : there;
            String key = keys.computeIfAbsent(sprite.contents().name(), name -> {
                String k = "t" + keys.size();
                textures.addProperty(k, name.toString());
                return k;
            });
            JsonArray face = new JsonArray();
            face.add(key);
            face.add(side == null ? null : side.getSerializedName());
            face.add(tint);
            face.add(info.shadeDirectionOverride() == null);
            for (int i = 0; i < 4; i++) {
                var p = new org.joml.Vector3f(quad.position(i));
                if (moved != null) {
                    moved.transformPosition(p);
                }
                near = Math.min(near, p.z);
                far = Math.max(far, p.z);
                face.add(round(p.x));
                face.add(round(p.y));
                face.add(round(p.z));
            }
            for (int i = 0; i < 4; i++) {
                long uv = quad.packedUV(i);
                face.add(round((net.minecraft.client.model.geom.builders.UVPair.unpackU(uv) - sprite.getU0()) / (sprite.getU1() - sprite.getU0())));
                face.add(round((net.minecraft.client.model.geom.builders.UVPair.unpackV(uv) - sprite.getV0()) / (sprite.getV1() - sprite.getV0())));
            }
            quads.add(face);
        }

        /** Faces recorded for Horizon to draw ({@link dev.copperbrew.fabric.game.Faces}): 16 numbers each. */
        void add(String sprite, int tint, JsonArray v) {
            String key = keys.computeIfAbsent(Identifier.parse(sprite), name -> {
                String k = "t" + keys.size();
                textures.addProperty(k, name.toString());
                return k;
            });
            for (int at = 0; at + 16 <= v.size(); at += 16) {
                JsonArray face = new JsonArray();
                face.add(key);
                face.add((String) null);
                face.add(tint);
                face.add(true);
                for (int i = 0; i < 12; i++) {
                    face.add(v.get(at + i));
                }
                for (int i = 0; i < 4; i++) {
                    face.add(round(v.get(at + (i < 2 ? 12 : 14)).getAsFloat() / 16));
                    face.add(round(v.get(at + (i == 0 || i == 3 ? 13 : 15)).getAsFloat() / 16));
                }
                quads.add(face);
            }
        }

        /** No thicker than a sprite item (a pixel, and its layers' small offsets). */
        boolean flat() {
            return far - near <= 1.5f / 16;
        }
    }

    /** The model's number in {@code models}; the same faces are kept once. */
    private int model(Faces faces, Identifier particle, boolean ambientOcclusion, JsonObject extra) {
        JsonObject model = extra == null ? new JsonObject() : extra;
        faces.textures.addProperty("particle", particle.toString());
        model.add("textures", faces.textures);
        model.addProperty("ambientocclusion", ambientOcclusion);
        model.add("quads", faces.quads);
        return numbered(model);
    }

    private int numbered(JsonObject model) {
        return known.computeIfAbsent(model, m -> {
            models.add(m);
            return models.size() - 1;
        });
    }
}
