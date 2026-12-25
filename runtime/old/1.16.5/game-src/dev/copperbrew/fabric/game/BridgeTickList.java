package dev.copperbrew.fabric.game;

import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ServerTickList;
import net.minecraft.world.level.TickPriority;

/** A block's or fluid's later updates (leaves settling, a sapling's check): Horizon keeps the schedule. */
final class BridgeTickList<T> extends ServerTickList<T> {
    private final BridgeLevel level;
    private final String kind;
    private final Function<T, ResourceLocation> name;

    BridgeTickList(BridgeLevel level, String kind, Function<T, ResourceLocation> name) {
        super(level, thing -> false, name, due -> { });
        this.level = level;
        this.kind = kind;
        this.name = name;
    }

    @Override
    public void scheduleTick(BlockPos pos, T thing, int delay, TickPriority priority) {
        level.bridge().askingIn(level.elsewhere(), () -> {
            level.bridge().scheduleTick(pos, kind, Later.name(kind.toUpperCase(java.util.Locale.ROOT), name.apply(thing).toString()), delay);
            return null;
        });
    }

    @Override
    public void tick() {
    }
}
