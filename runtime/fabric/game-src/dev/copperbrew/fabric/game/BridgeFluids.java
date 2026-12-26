package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

/**
 * The mods' fluids in the world. Horizon draws only water and lava itself, so each state of a mod's
 * fluid block gets a model: a block as high as the fluid stands there, with its pictures and colour.
 *
 * One that flows and gives no light is Horizon's to run and draw instead ({@link #flows}).
 *
 * <p>shortcut: one that glows is flat, with no slope towards a lower neighbour; until Horizon's fluids can give light.
 */
final class BridgeFluids {
    private static Object models; // a FluidStateModelSet

    /** How a fluid looks: its pictures at rest and flowing, and its colour. */
    record Look(Identifier still, Identifier flowing, int tint) {
    }

    private BridgeFluids() {
    }

    /** Null for a fluid no mod said the look of. */
    static Look look(FluidState fluid) {
        synchronized (BridgeFluids.class) {
            if (models == null) {
                var all = net.minecraft.client.renderer.block.FluidStateModelSet.bake(BridgeItemModels.baker().materials());
                models = new net.minecraft.client.renderer.block.FluidStateModelSet(all, null);
            }
        }
        var model = ((net.minecraft.client.renderer.block.FluidStateModelSet) models).get(fluid);
        if (model == null) {
            return null;
        }
        var tint = model.tintSource();
        return new Look(model.stillMaterial().sprite().contents().name(), model.flowingMaterial().sprite().contents().name(),
                tint == null ? -1 : tint.color(fluid.createLegacyBlock()));
    }

    /** The state's model, as {@link BridgeBakedModels} writes them; null when it is no fluid with a look. */
    static JsonObject model(BlockState state) {
        FluidState fluid = state.getFluidState();
        Look look = fluid.isEmpty() ? null : look(fluid);
        if (look == null) {
            return null;
        }
        boolean falling = fluid.hasProperty(net.minecraft.world.level.material.FlowingFluid.FALLING)
                && fluid.getValue(net.minecraft.world.level.material.FlowingFluid.FALLING);
        float h = falling ? 1 : fluid.getOwnHeight();
        JsonArray quads = new JsonArray();
        quads.add(face("still", "down", 0, 0, 1, 0, 0, 0, 1, 0, 0, 1, 0, 1, 0, 1, 0, 0, 1, 0, 1, 1));
        quads.add(face("still", h == 1 ? "up" : null, 1, h, 1, 1, h, 0, 0, h, 0, 0, h, 1, 1, 1, 1, 0, 0, 0, 0, 1));
        // A flowing picture holds two by two blocks; a side shows the lower part of one.
        float top = (1 - h) / 2;
        float[] uv = {0.5f, top, 0, top, 0, 0.5f, 0.5f, 0.5f};
        quads.add(face("flowing", "north", 0, h, 0, 1, h, 0, 1, 0, 0, 0, 0, 0, uv[0], uv[1], uv[2], uv[3], uv[4], uv[5], uv[6], uv[7]));
        quads.add(face("flowing", "south", 1, h, 1, 0, h, 1, 0, 0, 1, 1, 0, 1, uv[0], uv[1], uv[2], uv[3], uv[4], uv[5], uv[6], uv[7]));
        quads.add(face("flowing", "west", 0, h, 1, 0, h, 0, 0, 0, 0, 0, 0, 1, uv[0], uv[1], uv[2], uv[3], uv[4], uv[5], uv[6], uv[7]));
        quads.add(face("flowing", "east", 1, h, 0, 1, h, 1, 1, 0, 1, 1, 0, 0, uv[0], uv[1], uv[2], uv[3], uv[4], uv[5], uv[6], uv[7]));
        JsonObject textures = new JsonObject();
        textures.addProperty("still", look.still().toString());
        textures.addProperty("flowing", look.flowing().toString());
        textures.addProperty("particle", look.still().toString());
        JsonObject model = new JsonObject();
        model.add("textures", textures);
        model.addProperty("ambientocclusion", false);
        model.add("quads", quads);
        return model;
    }

    private static JsonArray face(String texture, String side, float... at) {
        JsonArray face = new JsonArray();
        face.add(texture);
        face.add(side);
        face.add(0);
        face.add(true);
        for (float one : at) {
            face.add(one);
        }
        return face;
    }

    /** How Horizon runs and draws a mod's fluid as one of its own; null for one that does not flow as water does. */
    static JsonObject flows(FluidState state) {
        if (!(state.getType() instanceof net.minecraft.world.level.material.FlowingFluid fluid)) {
            return null;
        }
        Look look = look(state);
        JsonObject world = new JsonObject();
        world.addProperty("bucket", false);
        world.addProperty("drop_off", 1);
        world.addProperty("slope_find_distance", 4);
        world.addProperty("tick_delay", 5);
        try {
            world.addProperty("tick_delay", Math.max(1, fluid.getTickDelay(null)));
        } catch (RuntimeException e) {
            // It asks the level: water's.
        }
        // Protected both, and renamed in older versions: told apart by what water answers, 4 and 1.
        for (var method : net.minecraft.world.level.material.FlowingFluid.class.getDeclaredMethods()) {
            if (method.getReturnType() == int.class && java.util.Arrays.equals(method.getParameterTypes(), new Class<?>[] {net.minecraft.world.level.LevelReader.class})) {
                try {
                    method.setAccessible(true);
                    boolean slope = (int) method.invoke(net.minecraft.world.level.material.Fluids.WATER, new Object[] {null}) == 4;
                    int own = (int) method.invoke(fluid, new Object[] {null});
                    world.addProperty(slope ? "slope_find_distance" : "drop_off", Math.max(1, Math.min(slope ? 4 : 7, own)));
                } catch (ReflectiveOperationException | RuntimeException e) {
                    // Water's.
                }
            }
        }
        JsonObject out = new JsonObject();
        out.addProperty("still", look.still().toString());
        out.addProperty("flowing", look.flowing().toString());
        out.addProperty("tint", look.tint() & 0xFFFFFFFFL);
        out.add("world", world);
        return out;
    }
}
