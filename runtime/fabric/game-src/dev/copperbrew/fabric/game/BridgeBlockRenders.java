package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.special.SpecialModelRenderer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * What the mods' block entity renderers draw in the world (a casting table's cast and metal, a
 * tank's fluid, the items on a crafting station), recorded as plain draw ops Horizon replays.
 *
 * <p>Each mod's own renderer runs as Minecraft runs it ({@code extractRenderState}, then
 * {@code submit}), into a collector that writes down what is submitted instead of drawing it:
 * custom geometry (quads through a {@code VertexConsumer}, as fluids are drawn) becomes quads of
 * named sprites, and items become item draws with their pose. The sprites' texture coordinates
 * name them: {@link BridgeAtlas} gives every stand-in sprite its own whole-number range of u, so a
 * vertex's u says whose texture it is. Nothing here knows any mod.
 */
final class BridgeBlockRenders {
    private BridgeBlockRenders() {
    }

    private static final Map<BlockEntityType<?>, BlockEntityRenderer<?, ?>> RENDERERS = new HashMap<>();
    private static final Set<String> FAILED = new HashSet<>();
    private static BlockEntityRendererProvider.Context context;

    /** Whether the block entity's type has a renderer of a mod (vanilla's are Horizon's own). */
    static synchronized boolean hasRenderer(BlockEntity entity) {
        return renderer(entity.getType()) != null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static BlockEntityRenderer<?, ?> renderer(BlockEntityType<?> type) {
        if (RENDERERS.containsKey(type)) {
            return RENDERERS.get(type);
        }
        BlockEntityRenderer<?, ?> made = null;
        var id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type);
        if (id != null) {
            try {
                BridgeModels.registerOnce();
                Field field = net.minecraft.client.renderer.blockentity.BlockEntityRenderers.class.getDeclaredField("PROVIDERS");
                field.setAccessible(true);
                var providers = (Map<BlockEntityType<?>, BlockEntityRendererProvider<?, ?>>) field.get(null);
                BlockEntityRendererProvider provider = providers.get(type);
                if (provider != null) {
                    made = provider.create(context());
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                System.err.println("Copperbrew: no renderer for block entity " + id + ": " + e);
            }
        }
        RENDERERS.put(type, made);
        return made;
    }

    private static BlockEntityRendererProvider.Context context() throws ReflectiveOperationException {
        if (context == null) {
            ItemModelResolver items = Allocate.instance(RecordingItems.class);
            net.minecraft.client.resources.model.sprite.SpriteGetter sprites =
                    id -> BridgeAtlas.sprite(id.atlasLocation(), id.texture());
            net.minecraft.client.gui.Font font = null;
            try {
                font = BridgeFont.create();
            } catch (RuntimeException | LinkageError | ReflectiveOperationException | java.io.IOException e) {
                // Text on blocks is left out.
            }
            context = new BlockEntityRendererProvider.Context(
                    Allocate.instance(net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher.class),
                    new net.minecraft.client.renderer.block.BlockModelResolver(BridgeModels.modelManager()), items,
                    BridgeModels.dispatcher(), net.minecraft.client.model.geom.EntityModelSet.vanilla(), font, sprites, BridgeModels.skins());
        }
        return context;
    }

    /** How the loaders name what a block entity tells its block's model (a cable's connections, a tank's fluid). */
    private static final List<String> DATA = List.of("getModelData", "getRenderData");
    private static final java.util.Map<net.minecraft.world.level.block.Block, Boolean> BY_DATA = new java.util.HashMap<>();

    /** Whether the block's look depends on more than its state: its faces are then read where it stands, by {@link #draw}. */
    static synchronized boolean byData(net.minecraft.world.level.block.state.BlockState state) {
        Boolean known = BY_DATA.get(state.getBlock());
        if (known == null) {
            try {
                BlockEntity made = state.getRenderShape() == net.minecraft.world.level.block.RenderShape.MODEL
                        ? HorizonExport.blockEntity(state.getBlock()) : null;
                known = made != null && DATA.stream().anyMatch(name -> answers(made.getClass(), name, 0));
            } catch (RuntimeException | LinkageError e) {
                known = false; // one that cannot stand outside a world
            }
            BY_DATA.put(state.getBlock(), known);
        }
        return known;
    }

    /** Whether a mod's class has its own answer to the loader's question {@code name}. */
    static boolean answers(Class<?> kind, String name, int parameters) {
        for (var m : kind.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == parameters && !m.getDeclaringClass().isInterface()
                    && !m.getDeclaringClass().getName().matches("net\\.(minecraft|neoforged|fabricmc).*")) {
                return true;
            }
        }
        return false;
    }

    /** The block's model as it is told by its block entity. */
    private static void model(BlockEntity entity, JsonArray ops) throws ReflectiveOperationException {
        var level = entity.getLevel();
        var pos = entity.getBlockPos();
        var state = entity.getBlockState();
        var seen = (net.minecraft.client.renderer.block.BlockAndTintGetter) Proxy.newProxyInstance(
                BridgeBlockRenders.class.getClassLoader(),
                new Class<?>[] {net.minecraft.client.renderer.block.BlockAndTintGetter.class}, (proxy, method, args) -> {
                    boolean here = args != null && pos.equals(args[0]);
                    return switch (method.getName()) {
                        case "getBlockTint" -> -1;
                        case "getModelData" -> (here ? entity : level).getClass().getMethod("getModelData", here ? new Class<?>[0]
                                : method.getParameterTypes()).invoke(here ? entity : level, here ? new Object[0] : args);
                        case "getBlockEntityRenderData" -> here ? entity.getClass().getMethod("getRenderData").invoke(entity) : null;
                        default -> method.getDeclaringClass().isInstance(level) ? method.invoke(level, args)
                                : method.isDefault() ? InvocationHandler.invokeDefault(proxy, method, args) : null;
                    };
                });
        var tints = net.minecraft.client.Minecraft.getInstance().getBlockColors().getTintSources(state);
        PoseStack pose = new PoseStack();
        faces(ops, null, null, out -> {
            try {
                BridgeBakedModels.collect(BridgeModels.modelManager().getBlockStateModelSet().get(state), seen, pos, state, (quad, side) -> {
                    if (side == null || net.minecraft.world.level.block.Block.shouldRenderFace(state, level.getBlockState(pos.relative(side)), side)) {
                        int tint = quad.materialInfo().tintIndex();
                        blockQuad(quad, pose, tint >= 0 && tint < tints.size() ? tints.get(tint).colorInWorld(state, seen, pos) | 0xFF000000 : -1, out);
                    }
                });
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /**
     * The draw ops of one block entity as its mod's renderer draws it now, in blocks from the
     * block's lower north-west corner; null when it has no renderer or the renderer failed.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static synchronized JsonArray draw(BlockEntity entity) {
        if ("minecraft".equals(BuiltInRegistries.BLOCK.getKey(entity.getBlockState().getBlock()).getNamespace())) {
            return null; // Horizon draws its own blocks; a mod's with a vanilla block entity (a head, a sign's text) it does not
        }
        BlockEntityRenderer renderer = renderer(entity.getType());
        boolean byData = byData(entity.getBlockState());
        if (renderer == null && !byData) {
            return null;
        }
        JsonArray ops = new JsonArray();
        try {
            if (byData) {
                model(entity, ops);
            }
            if (renderer == null) {
                return ops;
            }
            BlockEntityRenderState state = (BlockEntityRenderState) renderer.createRenderState();
            var pos = entity.getBlockPos();
            var camera = new net.minecraft.world.phys.Vec3(pos.getX() + 0.5, pos.getY() + 2.0, pos.getZ() + 0.5);
            renderer.extractRenderState(entity, state, 0f, camera, null);
            PoseStack pose = new PoseStack();
            SubmitNodeCollector collector = collector(ops);
            var seen = new net.minecraft.client.renderer.state.level.CameraRenderState();
            seen.pos = camera;
            seen.blockPos = net.minecraft.core.BlockPos.containing(camera);
            recording(ops, () -> renderer.submit(state, pose, collector, seen));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            Throwable e = failure;
            while (e.getCause() != null) {
                e = e.getCause();
            }
            String key = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()) + " " + e;
            if (FAILED.add(key)) {
                System.err.println("Copperbrew: block entity " + key + " could not be drawn");
                for (var line : e.getStackTrace()) {
                    System.err.println("    at " + line);
                    if (line.getClassName().startsWith("dev.copperbrew")) {
                        break;
                    }
                }
            }
            return null;
        }
        var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()) + "";
        var calls = new java.util.TreeSet<>(CALLS.get());
        CALLS.get().clear();
        if (ops.isEmpty() && !calls.isEmpty() && DRAWN_ONCE.add(type + calls)) {
            System.err.println("Copperbrew: block entity " + type + " renderer drew nothing kept; it called " + calls);
        }
        if (!ops.isEmpty() && DRAWN_ONCE.add(type)) {
            System.err.println("Copperbrew: block entity " + type + " drawn by its renderer: " + ops.size() + " ops, first "
                    + ops.get(0).toString().substring(0, Math.min(200, ops.get(0).toString().length())));
        }
        return ops;
    }

    private static final Set<String> DRAWN_ONCE = new HashSet<>();
    private static final ThreadLocal<Set<String>> CALLS = ThreadLocal.withInitial(HashSet::new);

    /**
     * A display mode Horizon knows: a mod's own (NeoForge lets mods add them, as Tinkers' casting
     * table does) is drawn as the vanilla one it falls back to, as NeoForge does for a model
     * without a transform for it.
     */
    private static ItemDisplayContext vanillaDisplay(ItemDisplayContext display) {
        for (int i = 0; i < 8; i++) {
            try {
                if (!(Boolean) ItemDisplayContext.class.getMethod("isModded").invoke(display)) {
                    return display;
                }
                Object fallback = ItemDisplayContext.class.getMethod("fallback").invoke(display);
                display = fallback instanceof ItemDisplayContext vanilla ? vanilla : ItemDisplayContext.FIXED;
            } catch (ReflectiveOperationException | RuntimeException e) {
                return display; // Not NeoForge: every mode is vanilla.
            }
        }
        return ItemDisplayContext.FIXED;
    }

    /** Records what {@code draw} draws with {@code type}: on the file {@code texture}, or on sprites for null. */
    private static void faces(JsonArray ops, String texture, RenderType type, java.util.function.Consumer<VertexConsumer> draw) {
        boolean twoSided = false;
        try {
            twoSided = type != null && !type.pipeline().isCull();
        } catch (RuntimeException | LinkageError e) {
            // Culled, as most are.
        }
        Vertices out = new Vertices(ops, texture, twoSided);
        draw.accept(out);
        out.close();
    }

    /** Whether the render type draws from an atlas (whose sprites say which texture a face has). */
    private static boolean atlas(RenderType type) {
        String texture = BridgeModels.textureOf(type);
        return texture == null || texture.contains(":atlas/");
    }

    /** The one of a call's arguments that is of this kind, or null. */
    private static <T> T given(Object[] args, Class<T> kind) {
        for (Object arg : args) {
            if (kind.isInstance(arg)) {
                return kind.cast(arg);
            }
        }
        return null;
    }

    private static void blockQuads(net.minecraft.client.renderer.block.dispatch.BlockStateModelPart part, PoseStack pose,
            int[] tints, VertexConsumer out) {
        for (int side = 0; side <= 6; side++) {
            for (var quad : part.getQuads(side == 6 ? null : net.minecraft.core.Direction.values()[side])) {
                int tint = quad.materialInfo().tintIndex();
                int color = tints != null && tint >= 0 && tint < tints.length ? tints[tint] | 0xFF000000 : -1;
                blockQuad(quad, pose, color, out);
            }
        }
    }

    private static void blockQuad(net.minecraft.client.resources.model.geometry.BakedQuad quad, PoseStack pose, int color, VertexConsumer out) {
        for (int i = 0; i < 4; i++) {
            long uv = quad.packedUV(i);
            out.addVertex(pose.last(), quad.position(i)).setColor(color)
                    .setUv(net.minecraft.client.model.geom.builders.UVPair.unpackU(uv), net.minecraft.client.model.geom.builders.UVPair.unpackV(uv));
        }
    }

    /** What an entity's renderer draws now, in blocks from its place; null if it has none or it failed. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static synchronized JsonArray drawEntity(net.minecraft.world.entity.Entity entity) {
        JsonArray ops = new JsonArray();
        try {
            var renderer = BridgeModels.entityRenderer(entity.getType());
            if (renderer == null) {
                return null;
            }
            var state = (net.minecraft.client.renderer.entity.state.EntityRenderState) ((net.minecraft.client.renderer.entity.EntityRenderer) renderer)
                    .createRenderState(entity, 1f);
            var offset = ((net.minecraft.client.renderer.entity.EntityRenderer) renderer).getRenderOffset(state);
            PoseStack pose = new PoseStack();
            pose.translate(offset.x, offset.y, offset.z);
            var camera = new net.minecraft.client.renderer.state.level.CameraRenderState();
            camera.orientation = BridgeModels.camera(entity);
            recording(ops, () -> ((net.minecraft.client.renderer.entity.EntityRenderer) renderer).submit(state, pose, collector(ops), camera));
            CALLS.get().clear();
        } catch (RuntimeException | LinkageError e) {
            if (FAILED.add(entity.getType() + " " + e)) {
                BridgeModels.note(BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()) + " could not be drawn: " + e
                        + (e.getStackTrace().length > 0 ? " at " + e.getStackTrace()[0] : "") + (e.getCause() == null ? ""
                        : " because of " + e.getCause() + (e.getCause().getStackTrace().length > 0 ? " at " + e.getCause().getStackTrace()[0] : "")));
            }
            return null;
        }
        return ops;
    }

    /** What a renderer draws of an entity's state under {@code pose}: for a creature on a screen. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static synchronized JsonArray drawState(net.minecraft.client.renderer.entity.state.EntityRenderState state, PoseStack pose, org.joml.Quaternionfc cameraAngle) {
        JsonArray ops = new JsonArray();
        try {
            net.minecraft.client.renderer.entity.EntityRenderer renderer = BridgeModels.entityRenderer(state.entityType);
            if (renderer == null) {
                renderer = net.minecraft.client.Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(state);
            }
            var camera = new net.minecraft.client.renderer.state.level.CameraRenderState();
            if (cameraAngle != null) {
                camera.orientation = cameraAngle.conjugate(new org.joml.Quaternionf()).rotateY((float) Math.PI);
            }
            var draws = renderer;
            recording(ops, () -> draws.submit(state, pose, collector(ops), camera));
            CALLS.get().clear();
        } catch (RuntimeException | LinkageError e) {
            if (FAILED.add(state.entityType + " " + e)) {
                BridgeModels.note(BuiltInRegistries.ENTITY_TYPE.getKey(state.entityType) + " could not be drawn on a screen: " + e);
            }
        }
        return ops;
    }

    /** The collector the renderers submit to: geometry, models, block models and items are recorded, the rest left out. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static SubmitNodeCollector collector(JsonArray ops) {
        InvocationHandler handler = new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                CALLS.get().add(method.getName());
                switch (method.getName()) {
                    case "order" -> {
                        return proxy;
                    }
                    case "submitCustomGeometry" -> {
                        var renderer = (SubmitNodeCollector.CustomGeometryRenderer) args[2];
                        var type = (RenderType) args[1];
                        faces(ops, atlas(type) ? null : BridgeModels.textureOf(type), type,
                                out -> renderer.render(((PoseStack) args[0]).last(), out));
                        return null;
                    }
                    case "submitModel" -> {
                        if (method.isDefault()) { // it comes back in the form with a render type and a place on the texture
                            return InvocationHandler.invokeDefault(proxy, method, args);
                        }
                        var model = (net.minecraft.client.model.Model) args[0];
                        var type = (RenderType) args[3];
                        var place = (net.minecraft.client.renderer.texture.UvMapping) args[7];
                        model.setupAnim(args[1]);
                        faces(ops, place != null ? null : BridgeModels.textureOf(type), type, out -> model.renderToBuffer(
                                (PoseStack) args[2], place != null ? place.wrap(out) : out, (Integer) args[4], (Integer) args[5], (Integer) args[6]));
                        return null;
                    }
                    case "submitText" -> {
                        var pose = ((PoseStack) args[0]).last();
                        int color = (Integer) args[7];
                        BridgeFont.draw((net.minecraft.util.FormattedCharSequence) args[3], (Float) args[1], (Float) args[2],
                                (color & 0xFC000000) == 0 ? color | 0xFF000000 : color, (place, x, y, tint) -> faces(ops, place.texture(), null, out -> {
                                    float top = y + place.up(), low = top + place.height(), right = x + place.width();
                                    out.addVertex(pose, x, top, 0).setColor(tint).setUv(place.u0(), place.v0());
                                    out.addVertex(pose, x, low, 0).setColor(tint).setUv(place.u0(), place.v1());
                                    out.addVertex(pose, right, low, 0).setColor(tint).setUv(place.u1(), place.v1());
                                    out.addVertex(pose, right, top, 0).setColor(tint).setUv(place.u1(), place.v0());
                                }));
                        return null;
                    }
                    case "submitMultiLayerBlockModel", "submitBlockModel" -> { // NeoForge has more of them, their parts elsewhere
                        faces(ops, null, given(args, RenderType.class), out -> {
                            for (var part : (List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart>) given(args, List.class)) {
                                blockQuads(part, (PoseStack) args[0], given(args, int[].class), out);
                            }
                        });
                        return null;
                    }
                    case "submitItem" -> {
                        return null; // baked item quads: items come through RecordingItems instead
                    }
                    case "hashCode" -> {
                        return System.identityHashCode(proxy);
                    }
                    case "equals" -> {
                        return proxy == args[0];
                    }
                    case "toString" -> {
                        return "Copperbrew's recording collector";
                    }
                    default -> {
                        if (method.isDefault()) {
                            return InvocationHandler.invokeDefault(proxy, method, args);
                        }
                        return null;
                    }
                }
            }
        };
        return (SubmitNodeCollector) Proxy.newProxyInstance(SubmitNodeCollector.class.getClassLoader(),
                new Class<?>[] {SubmitNodeCollector.class}, handler);
    }

    /**
     * Gathers faces of four vertices. Their texture is {@code texture} (a whole file, places on it 0
     * to 1), or for null the stand-in sprite their places lie on ({@link BridgeAtlas}).
     */
    private static final class Vertices implements VertexConsumer {
        private final JsonArray ops;
        private final String texture;
        private final boolean twoSided;
        private final float[] at = new float[12];
        private final float[] uv = new float[8];
        private int color;
        private int corner = -1;

        Vertices(JsonArray ops, String texture, boolean twoSided) {
            this.ops = ops;
            this.texture = texture;
            this.twoSided = twoSided;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            if (corner == 3) {
                close();
            }
            corner++;
            at[corner * 3] = x;
            at[corner * 3 + 1] = y;
            at[corner * 3 + 2] = z;
            if (corner == 0) {
                color = -1;
            }
            return this;
        }

        @Override
        public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            return setColor((alpha & 255) << 24 | (red & 255) << 16 | (green & 255) << 8 | blue & 255);
        }

        @Override
        public VertexConsumer setColor(int argb) {
            if (corner == 0) {
                color = argb;
            }
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            if (corner >= 0) {
                uv[corner * 2] = u;
                uv[corner * 2 + 1] = v;
            }
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv3(float u, float v) {
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            return this;
        }

        /** The last vertex has no end of its own: its face is done when the next begins, or at the very end. */
        void close() {
            boolean whole = corner == 3 && (color >>> 24) != 0;
            corner = -1;
            if (!whole) {
                return;
            }
            if (texture != null) {
                Faces.add(ops, texture, at, uv, color, twoSided);
                return;
            }
            float middle = (uv[0] + uv[2] + uv[4] + uv[6]) / 4f;
            var sprite = BridgeAtlas.spriteAt(middle);
            if (sprite == null) {
                return;
            }
            int index = (int) Math.floor(middle);
            float frame = sprite.getV1() > 0 ? sprite.getV1() : 1f;
            float[] own = uv.clone();
            for (int i = 0; i < 8; i += 2) {
                own[i] -= index;
                own[i + 1] /= frame;
            }
            Faces.add(ops, horizonSprite(sprite.contents().name()), at, own, color, twoSided);
        }
    }

    /** A texture's name as Horizon names sprites (vanilla's without {@code minecraft:}). */
    private static String horizonSprite(net.minecraft.resources.Identifier name) {
        return "minecraft".equals(name.getNamespace()) ? name.getPath() : name.toString();
    }

    /** An item drawn under {@code pose}: the stack (as saved), how it is shown, the pose's matrix. */
    static void item(JsonArray ops, ItemStack stack, ItemDisplayContext display, PoseStack pose) {
        if (stack.isEmpty()) {
            return;
        }
        JsonObject op = new JsonObject();
        op.addProperty("t", "item");
        op.addProperty("item", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
        op.addProperty("count", stack.getCount());
        try {
            var ops2 = HorizonExport.registries().createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE);
            ItemStack.CODEC.encodeStart(ops2, stack).result().ifPresent(tag -> op.addProperty("nbt", tag.toString()));
        } catch (RuntimeException e) {
            // Drawn as the plain item.
        }
        op.addProperty("display", display == null ? "fixed" : vanillaDisplay(display).getSerializedName());
        JsonArray parts = poseParts(pose.last().pose());
        JsonArray t = new JsonArray();
        t.add(parts.get(0));
        t.add(parts.get(1));
        t.add(parts.get(2));
        op.add("translate", t);
        JsonArray r = new JsonArray();
        r.add(parts.get(3));
        r.add(parts.get(4));
        r.add(parts.get(5));
        r.add(parts.get(6));
        op.add("rotate", r);
        JsonArray s = new JsonArray();
        s.add(parts.get(7));
        s.add(parts.get(8));
        s.add(parts.get(9));
        op.add("scale", s);
        ops.add(op);
    }

    /**
     * A pose split as Horizon takes it: move x, y, z; one turn as axis x, y, z and degrees; scale
     * x, y, z. The turn is the matrix's columns divided by their lengths (a mirrored matrix keeps
     * its mirror in the x scale), as an axis and angle from its unit quaternion.
     */
    static JsonArray poseParts(Matrix4f m) {
        Vector3f translation = m.getTranslation(new Vector3f());
        Vector3f scale = m.getScale(new Vector3f());
        var turn = new org.joml.Matrix3f(m);
        if (turn.determinant() < 0) {
            scale.x = -scale.x;
        }
        if (Math.abs(scale.x) > 1e-6f && Math.abs(scale.y) > 1e-6f && Math.abs(scale.z) > 1e-6f) {
            turn.m00 /= scale.x;
            turn.m01 /= scale.x;
            turn.m02 /= scale.x;
            turn.m10 /= scale.y;
            turn.m11 /= scale.y;
            turn.m12 /= scale.y;
            turn.m20 /= scale.z;
            turn.m21 /= scale.z;
            turn.m22 /= scale.z;
        } else {
            turn.identity();
        }
        var q = new org.joml.Quaternionf().setFromNormalized(turn).normalize();
        if (q.w < 0) {
            q.set(-q.x, -q.y, -q.z, -q.w);
        }
        float sin = (float) Math.sqrt(Math.max(0f, 1f - q.w * q.w));
        var axisAngle = sin < 1e-5f
                ? new org.joml.AxisAngle4f(0f, 0f, 1f, 0f)
                : new org.joml.AxisAngle4f((float) (2 * Math.acos(Math.min(1f, q.w))), q.x / sin, q.y / sin, q.z / sin);
        JsonArray out = new JsonArray();
        out.add(translation.x);
        out.add(translation.y);
        out.add(translation.z);
        out.add(axisAngle.x);
        out.add(axisAngle.y);
        out.add(axisAngle.z);
        out.add((float) Math.toDegrees(axisAngle.angle));
        out.add(scale.x);
        out.add(scale.y);
        out.add(scale.z);
        return out;
    }

    /** The ops being recorded on this thread (the renderer's items are written there). */
    private static final ThreadLocal<JsonArray> RECORDING = new ThreadLocal<>();

    /**
     * The item resolver the renderers are handed: each item a renderer asks to show becomes one
     * layer whose special renderer writes an item draw where the renderer then submits it.
     */
    static final class RecordingItems extends ItemModelResolver {
        @SuppressWarnings("unused")
        private RecordingItems() {
            super(null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public void updateForTopItem(ItemStackRenderState state, ItemStack stack, ItemDisplayContext display,
                net.minecraft.world.level.Level level, net.minecraft.world.entity.ItemOwner owner, int seed) {
            state.clear();
            if (stack.isEmpty()) {
                return;
            }
            try {
                Field context = ItemStackRenderState.class.getDeclaredField("displayContext");
                context.setAccessible(true);
                context.set(state, display);
            } catch (ReflectiveOperationException e) {
                // The display is named in the op.
            }
            state.newLayer().setupSpecialModel(new ItemDraw(display), stack.copy());
        }

        @Override
        public void updateForLiving(ItemStackRenderState state, ItemStack stack, ItemDisplayContext display,
                net.minecraft.world.entity.LivingEntity entity) {
            updateForTopItem(state, stack, display, null, null, 0);
        }

        @Override
        public void updateForNonLiving(ItemStackRenderState state, ItemStack stack, ItemDisplayContext display,
                net.minecraft.world.entity.Entity entity) {
            updateForTopItem(state, stack, display, null, null, 0);
        }

        @Override
        public void appendItemLayers(ItemStackRenderState state, ItemStack stack, ItemDisplayContext display,
                net.minecraft.world.level.Level level, net.minecraft.world.entity.ItemOwner owner, int seed) {
            if (!stack.isEmpty()) {
                state.newLayer().setupSpecialModel(new ItemDraw(display), stack.copy());
            }
        }
    }

    /** One recorded item: written to the ops of the draw under way when the renderer submits it. */
    private record ItemDraw(ItemDisplayContext display) implements SpecialModelRenderer<ItemStack> {
        @Override
        public void submit(ItemStack stack, PoseStack pose, SubmitNodeCollector collector, int light, int overlay,
                boolean foil, int outline) {
            JsonArray ops = RECORDING.get();
            if (ops != null && stack != null) {
                // A special model draws in the item's 0-to-1 box; Horizon draws an item about its centre.
                pose.pushPose();
                pose.translate(0.5f, 0.5f, 0.5f);
                item(ops, stack, display, pose);
                pose.popPose();
            }
        }

        @Override
        public void getExtents(java.util.function.Consumer<org.joml.Vector3fc> extents) {
            extents.accept(new Vector3f(0, 0, 0));
            extents.accept(new Vector3f(1, 1, 1));
        }

        @Override
        public ItemStack extractArgument(ItemStack stack) {
            return stack;
        }
    }

    /** Runs {@code draw} with its items recorded into {@code ops}. */
    static void recording(JsonArray ops, Runnable draw) {
        JsonArray before = RECORDING.get();
        RECORDING.set(ops);
        try {
            draw.run();
        } finally {
            RECORDING.set(before);
        }
    }
}
