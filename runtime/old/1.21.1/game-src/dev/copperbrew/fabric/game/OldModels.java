package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.PoseStack;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.AgeableListModel;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.HierarchicalModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;

import net.minecraft.world.level.block.state.BlockState;

/** Creatures and blocks as Minecraft 1.21.1's client, running unseen, made and draws them. */
final class OldModels {
    private OldModels() {
    }

    /** The renderer the client made for a creature type, if it draws one model. */
    static LivingEntityRenderer<?, ?> renderer(EntityType<?> type) {
        return any(type) instanceof LivingEntityRenderer<?, ?> living && root(living.getModel()) != null ? living : null;
    }

    /** A standing player's arms (right x, y, z, left x, y, z) with what the hands hold. */
    static float[] turned(net.minecraft.client.player.LocalPlayer player) throws ReflectiveOperationException {
        var renderer = (net.minecraft.client.renderer.entity.player.PlayerRenderer) Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(player);
        for (var method : net.minecraft.client.renderer.entity.player.PlayerRenderer.class.getDeclaredMethods()) {
            // setModelProperties, the only one of its shape: what each hand's item does to the arms.
            if (java.util.Arrays.equals(method.getParameterTypes(), new Class<?>[] {net.minecraft.client.player.AbstractClientPlayer.class})
                    && method.getReturnType() == void.class) {
                method.setAccessible(true);
                method.invoke(renderer, player);
            }
        }
        var model = renderer.getModel();
        model.setupAnim(player, 0, 0, 0, 0, 0);
        return new float[] {model.rightArm.xRot, model.rightArm.yRot, model.rightArm.zRot, model.leftArm.xRot, model.leftArm.yRot, model.leftArm.zRot};
    }

    /** The renderer the client made for an entity type. */
    static Object any(EntityType<?> type) {
        try {
            return ((Map<?, ?>) OldDraw.find(Minecraft.getInstance().getEntityRenderDispatcher().getClass(),
                    Minecraft.getInstance().getEntityRenderDispatcher(), "renderers")).get(type);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The part all others hang from; a model that keeps them in lists gets one made. Null for a model not made of parts. */
    static ModelPart root(EntityModel<?> model) {
        if (model instanceof HierarchicalModel<?> whole) {
            return whole.root();
        }
        if (!(model instanceof AgeableListModel<?>)) {
            return null;
        }
        Map<String, ModelPart> parts = new TreeMap<>();
        for (String list : new String[] {"headParts", "bodyParts"}) {
            try {
                var read = AgeableListModel.class.getDeclaredMethod(list);
                read.setAccessible(true);
                int n = 0;
                for (Object part : (Iterable<?>) read.invoke(model)) {
                    parts.put(String.format("%s%03d", list, n++), (ModelPart) part);
                }
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
        return new ModelPart(List.of(), parts);
    }

    /** Whether the block's look depends on its block entity's data: by what that tells, or what its model asks. */
    static boolean byData(BlockState state, net.minecraft.world.level.block.entity.BlockEntity made) {
        return BridgeBlockRenders.answers(made.getClass(), "getModelData", 0) || BridgeBlockRenders.answers(
                Minecraft.getInstance().getBlockRenderer().getBlockModel(state).getClass(), "getModelData", 4);
    }

    /** The block's model as it is told by its block entity. */
    private static void model(net.minecraft.world.level.block.entity.BlockEntity entity, OldDraw out) {
        var level = entity.getLevel();
        var pos = entity.getBlockPos();
        BlockState state = entity.getBlockState();
        var model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
        var data = model.getModelData(level, pos, state, entity.getModelData());
        for (int i = 0; i <= 6; i++) {
            Direction side = i == 6 ? null : Direction.values()[i];
            if (side != null && !net.minecraft.world.level.block.Block.shouldRenderFace(state, level, pos, side, pos.relative(side))) {
                continue;
            }
            for (var quad : model.getQuads(state, side, RandomSource.create(42), data, null)) {
                int color = quad.isTinted() ? Minecraft.getInstance().getBlockColors().getColor(state, level, pos, quad.getTintIndex()) : -1;
                out.add(OldDraw.of(quad), color | 0xFF000000);
            }
        }
    }

    /** What an entity's renderer draws now, as ops, in blocks from its place; null if it failed. */
    static synchronized JsonArray draw(Entity entity) {
        OldDraw out = new OldDraw();
        try {
            var all = Minecraft.getInstance().getEntityRenderDispatcher();
            all.overrideCameraOrientation(BridgeModels.camera(entity));
            var renderer = all.getRenderer(entity);
            var offset = renderer.getRenderOffset(entity, 1f);
            PoseStack pose = new PoseStack();
            pose.translate(offset.x, offset.y, offset.z);
            renderer.render(entity, entity.getYRot(), 1f, pose, out, 0xF000F0);
        } catch (RuntimeException | LinkageError e) {
            failed("entity " + net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()), e);
            return null;
        }
        return out.ops();
    }

    /** Every face of a block's model with nothing around it, the side it is hidden from and its tint. */
    static void faces(BlockState state, Faces out) {
        faces(state, null, null, out);
    }

    /** The same among neighbours, of one side only unless that is null. */
    static void faces(BlockState state, net.minecraft.world.level.BlockAndTintGetter around, Direction only, Faces out) {
        var model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
        var data = around == null ? net.neoforged.neoforge.client.model.data.ModelData.EMPTY
                : model.getModelData(around, net.minecraft.core.BlockPos.ZERO, state, net.neoforged.neoforge.client.model.data.ModelData.EMPTY);
        List<Direction> sides = new ArrayList<>(only == null ? List.of(Direction.values()) : List.of(only));
        if (only == null) {
            sides.add(null);
        }
        for (Direction side : sides) {
            for (var quad : model.getQuads(state, side, RandomSource.create(42), data, null)) {
                out.add(OldDraw.of(quad), side, quad.getTintIndex(), quad.isShade());
            }
        }
    }

    interface Faces {
        void add(OldDraw.Quad quad, Direction side, int tint, boolean shaded);
    }

    /** Whether a mod's own class answers for the block's model, whatever its files say. */
    static boolean own(BlockState state) {
        return !Minecraft.getInstance().getBlockRenderer().getBlockModel(state).getClass().getName().startsWith("net.minecraft.");
    }

    static JsonArray vector(org.joml.Vector3f v, float by) {
        JsonArray out = new JsonArray();
        out.add(v.x * by);
        out.add(v.y * by);
        out.add(v.z * by);
        return out;
    }

    /** How the item's model is held, shown and dropped, as a model file writes it. */
    static JsonObject display(net.minecraft.client.resources.model.BakedModel model) {
        JsonObject out = new JsonObject();
        for (var context : net.minecraft.world.item.ItemDisplayContext.values()) {
            var t = model.getTransforms().getTransform(context);
            // A display a mod added is one Horizon does not know.
            if (!context.getSerializedName().contains(":") && t != net.minecraft.client.renderer.block.model.ItemTransform.NO_TRANSFORM) {
                JsonObject one = new JsonObject();
                one.add("rotation", vector(t.rotation, 1));
                one.add("translation", vector(t.translation, 16)); // in pixels in the file
                one.add("scale", vector(t.scale, 1));
                out.add(context.getSerializedName(), one);
            }
        }
        return out;
    }

    /** A cube's faces as Horizon's {@code ModelPart} reads them: written the way the cube is drawn. */
    static void polygons(ModelPart.Cube cube, JsonArray polygons) {
        cube.compile(new PoseStack().last(), new com.mojang.blaze3d.vertex.VertexConsumer() {
            private JsonArray vertices = new JsonArray();
            private JsonObject vertex;

            @Override
            public com.mojang.blaze3d.vertex.VertexConsumer addVertex(float x, float y, float z) {
                vertex = new JsonObject();
                vertex.add("pos", vector(new org.joml.Vector3f(x, y, z), 16)); // drawn in blocks, kept in pixels
                return this;
            }

            @Override
            public com.mojang.blaze3d.vertex.VertexConsumer setColor(int red, int green, int blue, int alpha) {
                return this;
            }

            @Override
            public com.mojang.blaze3d.vertex.VertexConsumer setUv(float u, float v) {
                vertex.addProperty("u", u);
                vertex.addProperty("v", v);
                return this;
            }

            @Override
            public com.mojang.blaze3d.vertex.VertexConsumer setUv1(int u, int v) {
                return this;
            }

            @Override
            public com.mojang.blaze3d.vertex.VertexConsumer setUv2(int u, int v) {
                return this;
            }

            @Override
            public com.mojang.blaze3d.vertex.VertexConsumer setNormal(float x, float y, float z) {
                vertices.add(vertex);
                if (vertices.size() == 4) {
                    JsonObject polygon = new JsonObject();
                    polygon.add("vertices", vertices);
                    polygon.add("normal", vector(new org.joml.Vector3f(x, y, z), 1));
                    polygons.add(polygon);
                    vertices = new JsonArray();
                }
                return this;
            }
        }, 0, 0, -1);
    }

    private static final java.util.Set<Object> FAILED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Says once for each thing drawn why its own code failed, down to Copperbrew's. */
    static void failed(Object what, Throwable e) {
        if (FAILED.add(what + " " + e)) {
            System.err.println("Copperbrew: " + what + " could not be drawn: " + e);
            for (var line : e.getStackTrace()) {
                System.err.println("    at " + line);
                if (line.getClassName().startsWith("dev.copperbrew")) {
                    break;
                }
            }
            for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
                System.err.println("  because of " + cause + (cause.getStackTrace().length > 0 ? " at " + cause.getStackTrace()[0] : ""));
            }
        }
    }

    /** What a block entity's renderer draws now, as ops; null if it has none or it failed. */
    static synchronized JsonArray draw(net.minecraft.world.level.block.entity.BlockEntity entity) {
        var renderer = Minecraft.getInstance().getBlockEntityRenderDispatcher().getRenderer(entity);
        boolean byData = BridgeBlockRenders.byData(entity.getBlockState());
        if (renderer == null && !byData) {
            return null;
        }
        OldDraw out = new OldDraw();
        try {
            if (byData) {
                model(entity, out);
            }
            if (renderer == null) {
                return out.ops();
            }
            renderer.render(entity, 0f, new PoseStack(), out, 0xF000F0, net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY);
        } catch (RuntimeException | LinkageError e) {
            failed("block entity " + net.minecraft.core.registries.BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()), e);
            return null;
        }
        return out.ops();
    }
}
