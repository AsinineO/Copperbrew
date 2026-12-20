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
import java.util.Map;
import java.util.Set;
import net.minecraft.client.renderer.SubmitNodeCollector;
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
        if (id != null && !"minecraft".equals(id.getNamespace())) {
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
            context = new BlockEntityRendererProvider.Context(null, null, items,
                    BridgeModels.dispatcher(), net.minecraft.client.model.geom.EntityModelSet.vanilla(), font, sprites, null);
        }
        return context;
    }

    /**
     * The draw ops of one block entity as its mod's renderer draws it now, in blocks from the
     * block's lower north-west corner; null when it has no renderer or the renderer failed.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static synchronized JsonArray draw(BlockEntity entity) {
        BlockEntityRenderer renderer = renderer(entity.getType());
        if (renderer == null) {
            return null;
        }
        JsonArray ops = new JsonArray();
        try {
            BlockEntityRenderState state = (BlockEntityRenderState) renderer.createRenderState();
            var pos = entity.getBlockPos();
            var camera = new net.minecraft.world.phys.Vec3(pos.getX() + 0.5, pos.getY() + 2.0, pos.getZ() + 0.5);
            renderer.extractRenderState(entity, state, 0f, camera, null);
            PoseStack pose = new PoseStack();
            SubmitNodeCollector collector = collector(ops);
            recording(ops, () -> renderer.submit(state, pose, collector, null));
        } catch (RuntimeException | LinkageError e) {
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
    private static final ThreadLocal<Boolean> TWO_SIDED = ThreadLocal.withInitial(() -> false);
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

    /** The collector the renderers submit to: custom geometry and items are recorded, the rest left out. */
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
                        PoseStack pose = (PoseStack) args[0];
                        var renderer = (SubmitNodeCollector.CustomGeometryRenderer) args[2];
                        boolean twoSided = false;
                        try {
                            twoSided = !((net.minecraft.client.renderer.rendertype.RenderType) args[1]).pipeline().isCull();
                        } catch (RuntimeException | LinkageError e) {
                            // Culled, as most are.
                        }
                        TWO_SIDED.set(twoSided);
                        try {
                            renderer.render(pose.last(), vertices(ops));
                        } finally {
                            TWO_SIDED.set(false);
                        }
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

    /** A vertex consumer gathering quads: every fourth vertex closes one. */
    private static VertexConsumer vertices(JsonArray ops) {
        float[][] quad = new float[4][5];
        int[] color = new int[4];
        int[] at = {-1};
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "addVertex" -> {
                    if (args != null && args.length == 3 && args[0] instanceof Float) {
                        if (at[0] == 3) {
                            emit(ops, quad, color);
                            at[0] = -1;
                        }
                        at[0]++;
                        quad[at[0]][0] = (Float) args[0];
                        quad[at[0]][1] = (Float) args[1];
                        quad[at[0]][2] = (Float) args[2];
                        color[at[0]] = 0xFFFFFFFF;
                        if (at[0] == 3) {
                            // Closed once its attributes are set: by the next vertex or the end.
                            pending(ops, quad, color, at);
                        }
                        return proxy;
                    }
                    if (args != null && args.length == 11) {
                        // addVertex(x, y, z, color, u, v, overlay, light, nx, ny, nz)
                        if (at[0] == 3) {
                            emit(ops, quad, color);
                            at[0] = -1;
                        }
                        at[0]++;
                        quad[at[0]][0] = (Float) args[0];
                        quad[at[0]][1] = (Float) args[1];
                        quad[at[0]][2] = (Float) args[2];
                        color[at[0]] = (Integer) args[3];
                        quad[at[0]][3] = (Float) args[4];
                        quad[at[0]][4] = (Float) args[5];
                        if (at[0] == 3) {
                            emit(ops, quad, color);
                            at[0] = -1;
                        }
                        return null;
                    }
                    return InvocationHandler.invokeDefault(proxy, method, args);
                }
                case "setColor" -> {
                    if (at[0] >= 0) {
                        if (args.length == 1) {
                            color[at[0]] = (Integer) args[0];
                        } else if (args[0] instanceof Integer) {
                            color[at[0]] = ((Integer) args[3] & 255) << 24 | ((Integer) args[0] & 255) << 16
                                    | ((Integer) args[1] & 255) << 8 | ((Integer) args[2] & 255);
                        } else {
                            return InvocationHandler.invokeDefault(proxy, method, args);
                        }
                    }
                    return proxy;
                }
                case "setUv" -> {
                    if (at[0] >= 0) {
                        quad[at[0]][3] = (Float) args[0];
                        quad[at[0]][4] = (Float) args[1];
                        if (at[0] == 3) {
                            pending(ops, quad, color, at);
                        }
                    }
                    return proxy;
                }
                case "hashCode" -> {
                    return System.identityHashCode(proxy);
                }
                case "equals" -> {
                    return proxy == args[0];
                }
                case "toString" -> {
                    return "Copperbrew's recording vertices";
                }
                default -> {
                    if (method.isDefault()) {
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    return method.getReturnType() == VertexConsumer.class ? proxy : null;
                }
            }
        };
        return (VertexConsumer) Proxy.newProxyInstance(VertexConsumer.class.getClassLoader(),
                new Class<?>[] {VertexConsumer.class}, handler);
    }

    /**
     * The fourth vertex has its place: the quad is written now and rewritten as its colour and
     * texture coordinates arrive (the last op is replaced), so a quad is never lost at the end.
     */
    private static void pending(JsonArray ops, float[][] quad, int[] color, int[] at) {
        if (!ops.isEmpty() && ops.get(ops.size() - 1).getAsJsonObject().has("open")) {
            ops.remove(ops.size() - 1);
        }
        JsonObject op = quadOp(quad, color);
        if (op != null) {
            op.addProperty("open", true);
            ops.add(op);
        }
    }

    private static void emit(JsonArray ops, float[][] quad, int[] color) {
        if (!ops.isEmpty() && ops.get(ops.size() - 1).getAsJsonObject().has("open")) {
            ops.remove(ops.size() - 1);
        }
        JsonObject op = quadOp(quad, color);
        if (op != null) {
            ops.add(op);
        }
    }

    /** A quad of one sprite: its corners in blocks, its texture rectangle in texels (16 a side). */
    private static JsonObject quadOp(float[][] quad, int[] color) {
        float u = (quad[0][3] + quad[1][3] + quad[2][3] + quad[3][3]) / 4f;
        var sprite = BridgeAtlas.spriteAt(u);
        if (sprite == null) {
            return null;
        }
        int index = (int) Math.floor(u);
        float frame = sprite.getV1() > 0 ? sprite.getV1() : 1f;
        float u0 = Float.MAX_VALUE, u1 = -Float.MAX_VALUE, v0 = Float.MAX_VALUE, v1 = -Float.MAX_VALUE;
        for (float[] v : quad) {
            u0 = Math.min(u0, v[3] - index);
            u1 = Math.max(u1, v[3] - index);
            v0 = Math.min(v0, v[4] / frame);
            v1 = Math.max(v1, v[4] / frame);
        }
        JsonObject op = new JsonObject();
        op.addProperty("t", "quad");
        op.addProperty("sprite", horizonSprite(sprite.contents().name()));
        // Horizon maps the rectangle's (u0, v0) corner onto the first corner: start there, keeping
        // the quad's winding (which way it faces).
        int start = 0;
        float best = Float.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            float du = quad[i][3] - index - u0;
            float dv = quad[i][4] / frame - v0;
            if (du * du + dv * dv < best) {
                best = du * du + dv * dv;
                start = i;
            }
        }
        JsonArray corners = new JsonArray();
        for (int k = 0; k < 4; k++) {
            float[] v = quad[(start + k) % 4];
            corners.add(v[0]);
            corners.add(v[1]);
            corners.add(v[2]);
        }
        op.add("c", corners);
        if (TWO_SIDED.get()) {
            // Drawn without culling in Java: Horizon culls, so the back is a quad of its own.
            JsonArray back = new JsonArray();
            for (int k = 0; k < 4; k++) {
                float[] v = quad[(start + 4 - k) % 4];
                back.add(v[0]);
                back.add(v[1]);
                back.add(v[2]);
            }
            op.add("back", back);
        }
        JsonArray uv = new JsonArray();
        // Per corner texture coordinates, in texels: Horizon's quad takes one rectangle, so the
        // corners' own order is sent too and the bridge maps the rectangle onto it.
        uv.add(u0 * 16f);
        uv.add(v0 * 16f);
        uv.add(u1 * 16f);
        uv.add(v1 * 16f);
        op.add("uv", uv);
        JsonArray each = new JsonArray();
        for (float[] v : quad) {
            each.add((v[3] - index) * 16f);
            each.add(v[4] / frame * 16f);
        }
        op.add("uvs", each);
        op.addProperty("tint", color[0] & 0xFFFFFF);
        op.addProperty("alpha", (color[0] >>> 24) & 255);
        return op;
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
