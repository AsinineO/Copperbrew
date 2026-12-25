package dev.copperbrew.fabric.game;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.color.block.BlockColor;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;

/** A block's colours one tint index at a time, as 26.3 keeps them; 1.21.1 has one function for all. */
final class Tints {
    /** The most tint indices a block model is asked about. */
    private static final int MOST = 4;

    record Source(BlockColor colours, int index) {
        int color(BlockState state) {
            return colorInWorld(state, null, null);
        }

        int colorInWorld(BlockState state, BlockAndTintGetter level, BlockPos pos) {
            return 0xFF000000 | colours.getColor(state, level, pos, index);
        }
    }

    private Tints() {
    }

    static List<Source> sources(BlockColors colors, BlockState state) {
        BlockColor found = null;
        try {
            for (var field : BlockColors.class.getDeclaredFields()) {
                field.setAccessible(true);
                Object map = field.get(colors);
                // NeoForge keys it by block, Minecraft and Fabric by number.
                if (map instanceof java.util.Map<?, ?> m && m.get(state.getBlock()) instanceof BlockColor c) {
                    found = c;
                } else if (map instanceof net.minecraft.core.IdMapper<?> m && m.byId(
                        net.minecraft.core.registries.BuiltInRegistries.BLOCK.getId(state.getBlock())) instanceof BlockColor c) {
                    found = c;
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        List<Source> sources = new ArrayList<>();
        if (found != null) {
            for (int i = 0; i < MOST; i++) {
                sources.add(new Source(found, i));
            }
            while (!sources.isEmpty() && plain(sources.getLast(), state)) {
                sources.removeLast();
            }
        }
        return sources;
    }

    private static boolean plain(Source source, BlockState state) {
        try {
            return source.color(state) == -1;
        } catch (RuntimeException needsWorld) {
            return false;
        }
    }
}
