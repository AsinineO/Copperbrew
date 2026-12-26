package dev.copperbrew.old.game;

import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import net.minecraft.block.Block;
import net.minecraftforge.fluids.BlockFluidBase;
import net.minecraftforge.fluids.BlockFluidClassic;

/** The mods' fluids that Horizon runs and draws as its own: Forge's that flow down in eighths, as water does, and give no light. */
final class Fluids {
    private Fluids() {
    }

    static boolean horizons(Block block) {
        return block instanceof BlockFluidClassic && block.lightValue == 0 && ((BlockFluidClassic) block).getFluid() != null
                && ((BlockFluidClassic) block).getFluid().getDensity() >= 0 && number(block, "quantaPerBlock") == 8;
    }

    /** What the export says of one of them. */
    static JsonObject told(Block block, String still, String flowing) {
        JsonObject world = new JsonObject();
        world.addProperty("bucket", false);
        world.addProperty("tick_delay", Math.max(1, number(block, "tickRate")));
        JsonObject out = new JsonObject();
        out.addProperty("still", still);
        out.addProperty("flowing", flowing);
        out.addProperty("tint", (((BlockFluidClassic) block).getFluid().getColor() | 0xFF000000) & 0xFFFFFFFFL);
        out.add("world", world);
        return out;
    }

    private static int number(Block block, String name) {
        try {
            Field field = BlockFluidBase.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.getInt(block);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
