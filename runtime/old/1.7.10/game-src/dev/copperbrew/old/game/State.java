package dev.copperbrew.old.game;

import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.block.Block;
import net.minecraft.init.Blocks;

/** A block with its metadata: all this game keeps of one. There is one object for each. */
final class State {
    static final State AIR = of(Blocks.air, 0);
    private static Map<Block, State[]> all;

    final Block block;
    final int meta;

    private State(Block block, int meta) {
        this.block = block;
        this.meta = meta;
    }

    static State of(Block block, int meta) {
        if (all == null) {
            all = new IdentityHashMap<>();
        }
        State[] states = all.computeIfAbsent(block, b -> {
            State[] made = new State[16];
            for (int i = 0; i < 16; i++) {
                made[i] = new State(b, i);
            }
            return made;
        });
        return states[meta & 15];
    }

    @Override
    public String toString() {
        return Names.name(block) + "/" + meta;
    }
}
