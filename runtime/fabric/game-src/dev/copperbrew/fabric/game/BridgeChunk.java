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
    /** Horizon's heights by kind, until a block of the chunk changes. */
    java.util.Map<net.minecraft.world.level.levelgen.Heightmap.Types, int[]> heights;

    @SuppressWarnings("unused")
    private BridgeChunk() {
        super(null, null);
        throw new AssertionError("allocated, never constructed");
    }

    static BridgeChunk create(BridgeLevel level, int x, int z) throws ReflectiveOperationException {
        BridgeChunk chunk = Allocate.instance(BridgeChunk.class);
        chunk.bridgeLevel = level;
        chunk.heights = new java.util.EnumMap<>(net.minecraft.world.level.levelgen.Heightmap.Types.class);
        BridgeClient.set(net.minecraft.world.level.chunk.ChunkAccess.class, chunk, "chunkPos", new ChunkPos(x, z));
        BridgeClient.set(net.minecraft.world.level.chunk.ChunkAccess.class, chunk, "levelHeightAccessor", level);
        BridgeClient.set(net.minecraft.world.level.chunk.ChunkAccess.class, chunk, "sections",
                new LevelChunkSection[level.getSectionsCount()]);
        BridgeClient.set(LevelChunk.class, chunk, "level", level);
        // A block entity's setChanged marks its chunk unsaved: Copperbrew saves the mods' block
        // entities itself (BridgeLevel.saveBlockEntities), so the mark needs no listener.
        BridgeClient.set(LevelChunk.class, chunk, "unsavedListener", (LevelChunk.UnsavedListener) pos -> { });
        // The chunk's own lists, empty, as a constructed chunk's start: structure starts and
        // references (structures are not bridged yet, so none touch it), pending block entities
        // and heightmaps (heights are Horizon's, see getHeight).
        for (String map : new String[] {"structureStarts", "structureReferences", "pendingBlockEntities", "blockEntities"}) {
            BridgeClient.set(net.minecraft.world.level.chunk.ChunkAccess.class, chunk, map, new java.util.HashMap<>());
        }
        BridgeClient.set(net.minecraft.world.level.chunk.ChunkAccess.class, chunk, "heightmaps",
                new java.util.EnumMap<>(net.minecraft.world.level.levelgen.Heightmap.Types.class));
        return chunk;
    }

    // In a mod dimension, the chunk's structures are the ones its generator places there.

    @Override
    public java.util.Map<net.minecraft.world.level.levelgen.structure.Structure, net.minecraft.world.level.levelgen.structure.StructureStart> getAllStarts() {
        var starts = BridgeDimensions.currentStarts(getPos().x(), getPos().z());
        return starts != null ? starts : super.getAllStarts();
    }

    @Override
    public net.minecraft.world.level.levelgen.structure.StructureStart getStartForStructure(net.minecraft.world.level.levelgen.structure.Structure structure) {
        var starts = BridgeDimensions.currentStarts(getPos().x(), getPos().z());
        return starts != null ? starts.get(structure) : super.getStartForStructure(structure);
    }

    @Override
    public java.util.Map<net.minecraft.world.level.levelgen.structure.Structure, it.unimi.dsi.fastutil.longs.LongSet> getAllReferences() {
        var references = BridgeDimensions.currentReferences(getPos().x(), getPos().z());
        return references != null ? references : super.getAllReferences();
    }

    @Override
    public it.unimi.dsi.fastutil.longs.LongSet getReferencesForStructure(net.minecraft.world.level.levelgen.structure.Structure structure) {
        var references = BridgeDimensions.currentReferences(getPos().x(), getPos().z());
        return references != null ? references.getOrDefault(structure, it.unimi.dsi.fastutil.longs.LongSets.EMPTY_SET)
                : super.getReferencesForStructure(structure);
    }

    @Override
    public LevelChunkSection getSection(int index) {
        LevelChunkSection[] sections = super.getSections();
        if (sections[index] == null) {
            ChunkPos pos = getPos();
            int sy = bridgeLevel.getSectionYFromSectionIndex(index);
            sections[index] = bridgeLevel.bridge().askingIn(bridgeLevel.elsewhere(),
                    () -> bridgeLevel.bridge().section(pos.x(), sy, pos.z()));
        }
        return sections[index];
    }

    @Override
    public net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> getNoiseBiome(int x, int y, int z) {
        getSection(Math.max(0, Math.min(bridgeLevel.getSectionsCount() - 1, bridgeLevel.getSectionIndex(y << 2)))); // older Minecrafts read the array
        return super.getNoiseBiome(x, y, z);
    }

    @Override
    public int getHeight(net.minecraft.world.level.levelgen.Heightmap.Types type, int x, int z) {
        return bridgeLevel.getHeight(type, (getPos().x() << 4) + (x & 15), (getPos().z() << 4) + (z & 15)) - 1;
    }

    /**
     * A mod writing straight into the chunk ({@code level.getChunk(pos).setBlockState}): the write
     * goes to Horizon's world as the level's own writes do, quietly (no neighbour updates, as a
     * chunk write makes none). Answers the state it replaced, or null if nothing changed.
     */
    @Override
    public BlockState setBlockState(BlockPos pos, BlockState state, int flags) {
        BlockState old = getBlockState(pos);
        if (old == state) {
            return null;
        }
        return bridgeLevel.setBlock(pos, state, net.minecraft.world.level.block.Block.UPDATE_CLIENTS) ? old : null;
    }

    /** Forgets the copy of the section at section Y {@code sectionY}: Horizon changed it. */
    void forgetSection(int sectionY) {
        heights.clear();
        LevelChunkSection[] sections = super.getSections();
        int index = sectionY - bridgeLevel.getMinSectionY();
        if (index >= 0 && index < sections.length) {
            sections[index] = null;
        }
    }

    void forgetAll() {
        heights.clear();
        java.util.Arrays.fill(super.getSections(), null);
    }

    /** Keeps a copied section current after a write: {@code state} null forgets it. */
    void written(BlockPos pos, BlockState state) {
        heights.clear();
        LevelChunkSection[] sections = super.getSections();
        int index = getSectionIndex(pos.getY());
        if (index < 0 || index >= sections.length || sections[index] == null) {
            return;
        }
        if (state == null) {
            sections[index] = null;
        } else {
            sections[index].setBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, state, false);
        }
    }

    @Override
    public LevelChunkSection[] getSections() {
        LevelChunkSection[] sections = super.getSections();
        for (int i = 0; i < sections.length; i++) {
            getSection(i);
        }
        return sections;
    }

    // The level keeps the block entities.

    @Override
    public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos pos, EntityCreationType creation) {
        return bridgeLevel.getBlockEntity(pos);
    }

    @Override
    public void setBlockEntity(net.minecraft.world.level.block.entity.BlockEntity entity) {
        bridgeLevel.setBlockEntity(entity);
    }

    @Override
    public void addAndRegisterBlockEntity(net.minecraft.world.level.block.entity.BlockEntity entity) {
        bridgeLevel.setBlockEntity(entity);
    }

    @Override
    public void removeBlockEntity(BlockPos pos) {
        bridgeLevel.removeBlockEntity(pos);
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
