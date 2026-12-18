package dev.copperbrew.fabric.game;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;

/**
 * A chunk of a {@link BridgeLevel}, as code that reads whole sections sees it (a tree's search for
 * flowers, {@code BlockScanUtils}). Horizon holds the chunk: a section is copied from it the first
 * time it is read ({@code q:"section"}), and the copy is dropped when any block changes. Single
 * blocks are read from Horizon directly.
 */
final class BridgeChunk extends LevelChunk {
    private BridgeLevel bridgeLevel;

    @SuppressWarnings("unused")
    private BridgeChunk() {
        super(null, null);
        throw new AssertionError("allocated, never constructed");
    }

    static BridgeChunk create(BridgeLevel level, int x, int z) throws ReflectiveOperationException {
        BridgeChunk chunk = Allocate.instance(BridgeChunk.class);
        chunk.bridgeLevel = level;
        BridgeClient.set(net.minecraft.world.level.chunk.ChunkAccess.class, chunk, "chunkPos", new ChunkPos(x, z));
        BridgeClient.set(net.minecraft.world.level.chunk.ChunkAccess.class, chunk, "levelHeightAccessor", level);
        BridgeClient.set(net.minecraft.world.level.chunk.ChunkAccess.class, chunk, "sections",
                new LevelChunkSection[level.getSectionsCount()]);
        BridgeClient.set(LevelChunk.class, chunk, "level", level);
        return chunk;
    }

    @Override
    public LevelChunkSection getSection(int index) {
        LevelChunkSection[] sections = super.getSections();
        if (sections[index] == null) {
            ChunkPos pos = getPos();
            sections[index] = bridgeLevel.bridge().section(pos.x(), bridgeLevel.getSectionYFromSectionIndex(index), pos.z());
        }
        return sections[index];
    }

    @Override
    public LevelChunkSection[] getSections() {
        LevelChunkSection[] sections = super.getSections();
        for (int i = 0; i < sections.length; i++) {
            getSection(i);
        }
        return sections;
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        return bridgeLevel.getBlockState(pos);
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return bridgeLevel.getFluidState(pos);
    }

    @Override
    public Level getLevel() {
        return bridgeLevel;
    }
}
