package dev.copperbrew.fabric.game;

import java.util.EnumMap;
import java.util.HashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;

/**
 * A chunk of Horizon's world, its sections copied when first read. Minecraft 1.16.5 knows heights 0 to 255
 * alone: code that walks {@link #getSections} sees those, a block asked for by its place is found at any height.
 *
 * <p>Allocated without its constructor; the level keeps the block entities.
 */
public class BridgeChunk extends LevelChunk {
    /** The heights 26.3's worlds have, in sections. */
    private static final int LOWEST = -4, COUNT = 24;

    private BridgeLevel bridgeLevel;
    private LevelChunkSection[] copies;
    java.util.Map<Heightmap.Types, int[]> heights;

    @SuppressWarnings("unused")
    private BridgeChunk() {
        super(null, null, null);
        throw new AssertionError("allocated, never constructed");
    }

    static BridgeChunk create(BridgeLevel level, int x, int z) throws ReflectiveOperationException {
        BridgeChunk chunk = Allocate.instance(BridgeChunk.class);
        chunk.bridgeLevel = level;
        chunk.heights = new EnumMap<>(Heightmap.Types.class);
        chunk.copies = new LevelChunkSection[COUNT];
        BridgeClient.set(LevelChunk.class, chunk, "chunkPos", new ChunkPos(x, z));
        BridgeClient.set(LevelChunk.class, chunk, "sections", new LevelChunkSection[16]);
        BridgeClient.set(LevelChunk.class, chunk, "level", level);
        for (String map : new String[] {"structureStarts", "structuresRefences", "pendingBlockEntities", "blockEntities"}) {
            BridgeClient.set(LevelChunk.class, chunk, map, new HashMap<>());
        }
        BridgeClient.set(LevelChunk.class, chunk, "heightmaps", new EnumMap<>(Heightmap.Types.class));
        return chunk;
    }

    /** The section at section height {@code sy}. */
    LevelChunkSection section(int sy) {
        int index = sy - LOWEST;
        if (index < 0 || index >= COUNT) {
            return new LevelChunkSection(sy << 4);
        }
        if (copies[index] == null) {
            ChunkPos pos = getPos();
            copies[index] = bridgeLevel.bridge().askingIn(bridgeLevel.elsewhere(),
                    () -> bridgeLevel.bridge().section(pos.x, sy, pos.z));
        }
        return copies[index];
    }

    @Override
    public LevelChunkSection[] getSections() {
        LevelChunkSection[] sections = super.getSections();
        for (int i = 0; i < sections.length; i++) {
            sections[i] = section(i);
        }
        return sections;
    }

    @Override
    public int getHeight(Heightmap.Types type, int x, int z) {
        return bridgeLevel.getHeight(type, (getPos().x << 4) + (x & 15), (getPos().z << 4) + (z & 15)) - 1;
    }

    /** A mod writing straight into the chunk: as the level's own writes, quietly. */
    @Override
    public BlockState setBlockState(BlockPos pos, BlockState state, boolean moved) {
        BlockState old = getBlockState(pos);
        return old != state && bridgeLevel.setBlock(pos, state, 2) ? old : null;
    }

    /** Forgets the copy of the section at section height {@code sy}: Horizon changed it. */
    void forgetSection(int sy) {
        heights.clear();
        if (sy >= LOWEST && sy < LOWEST + COUNT) {
            copies[sy - LOWEST] = null;
        }
    }

    void forgetAll() {
        heights.clear();
        java.util.Arrays.fill(copies, null);
    }

    /** Keeps a copied section current after a write: {@code state} null forgets it. */
    void written(BlockPos pos, BlockState state) {
        heights.clear();
        int index = (pos.getY() >> 4) - LOWEST;
        if (index < 0 || index >= COUNT || copies[index] == null) {
            return;
        }
        if (state == null) {
            copies[index] = null;
        } else {
            copies[index].setBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, state, false);
        }
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos pos, EntityCreationType creation) {
        return bridgeLevel.getBlockEntity(pos);
    }

    @Override
    public void setBlockEntity(BlockPos pos, BlockEntity entity) {
        bridgeLevel.setBlockEntity(pos, entity);
    }

    @Override
    public void addBlockEntity(BlockEntity entity) {
        bridgeLevel.setBlockEntity(entity.getBlockPos(), entity);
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
