package dev.copperbrew.old.game;

import java.util.Arrays;
import java.util.Collection;
import net.minecraft.block.Block;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.ChunkPosition;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraft.world.biome.WorldChunkManager;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

/**
 * A chunk of a {@link BridgeWorld}: a section is copied from Horizon when it is read, and writes go there. A
 * copy serves one request, except during a server tick, for which Horizon says what changed since the last.
 */
final class BridgeChunk extends Chunk {
    private static final int HEIGHTS = 16;
    private static final int NEVER = -1;
    /** By section, and one for the heights: the request each was read in, and whether it has changed since. */
    private final int[] read = new int[HEIGHTS + 1];
    private final boolean[] stale = new boolean[HEIGHTS + 1];
    private int missing = NEVER;
    private int[] heights;

    BridgeChunk(BridgeWorld world, int x, int z) {
        super(world, x, z);
        Arrays.fill(read, NEVER);
        isTerrainPopulated = true;
        isLightPopulated = true;
        isChunkLoaded = true;
    }

    private boolean old(int index) {
        return read[index] != BridgeWorld.epoch && (!BridgeWorld.kept || read[index] == NEVER || stale[index]);
    }

    private void done(int index) {
        read[index] = BridgeWorld.epoch;
        stale[index] = false;
    }

    private ExtendedBlockStorage section(int index) {
        if (old(index)) {
            ExtendedBlockStorage now = missing == BridgeWorld.epoch ? null : Ops.section((BridgeWorld) worldObj, xPosition, index, zPosition);
            if (now == null) {
                missing = BridgeWorld.epoch;
                return new ExtendedBlockStorage(index << 4, true); // not loaded there: empty for now
            }
            storageArrays[index] = now;
            done(index);
        }
        return storageArrays[index];
    }

    void changed(int index) {
        if (index >= 0 && index < HEIGHTS) {
            stale[index] = true;
        }
        stale[HEIGHTS] = true;
    }

    void forget() {
        Arrays.fill(read, NEVER);
        missing = NEVER;
    }

    /** Whether Horizon has the chunk loaded. */
    boolean there() {
        if (missing == BridgeWorld.epoch) {
            return false;
        }
        for (int i = 0; i < HEIGHTS; i++) {
            if (!old(i)) {
                return true;
            }
        }
        section(4);
        return missing != BridgeWorld.epoch;
    }

    State state(int x, int y, int z) {
        if (y < 0 || y > 255) {
            return State.AIR;
        }
        ExtendedBlockStorage section = section(y >> 4);
        return State.of(section.getBlockByExtId(x & 15, y & 15, z & 15), section.getExtBlockMetadata(x & 15, y & 15, z & 15));
    }

    private void put(int x, int y, int z, State state) {
        ExtendedBlockStorage section = section(y >> 4);
        section.setExtBlockID(x & 15, y & 15, z & 15, state.block);
        section.setExtBlockMetadata(x & 15, y & 15, z & 15, state.meta);
    }

    @Override
    public Block getBlock(int x, int y, int z) {
        return y < 0 || y > 255 ? State.AIR.block : section(y >> 4).getBlockByExtId(x & 15, y & 15, z & 15);
    }

    @Override
    public int getBlockMetadata(int x, int y, int z) {
        return y < 0 || y > 255 ? 0 : section(y >> 4).getExtBlockMetadata(x & 15, y & 15, z & 15);
    }

    @Override
    public ExtendedBlockStorage[] getBlockStorageArray() {
        for (int i = 0; i < storageArrays.length; i++) {
            section(i);
        }
        return storageArrays;
    }

    /** For this request only: Horizon is about to make it so. */
    void pretend(At pos, State state) {
        if (pos.y() >= 0 && pos.y() < 256) {
            put(pos.x(), pos.y(), pos.z(), state);
            stale[pos.y() >> 4] = true;
        }
    }

    @Override
    public boolean setBlockIDWithMetadata(int x, int y, int z, Block block, int meta) {
        return write(x, y, z, State.of(block, meta), true);
    }

    @Override
    public boolean setBlockMetadata(int x, int y, int z, int meta) {
        return write(x, y, z, State.of(getBlock(x, y, z), meta), false);
    }

    /** As Minecraft's own does it, with Horizon's world written where the light would be worked out. */
    private boolean write(int x, int y, int z, State state, boolean whole) {
        BridgeWorld world = (BridgeWorld) worldObj;
        State old = state(x, y, z);
        if (old == state || y < 0 || y > 255) {
            return false;
        }
        int wx = xPosition << 4 | x;
        int wz = zPosition << 4 | z;
        boolean other = old.block != state.block;
        if (other) {
            old.block.onBlockPreDestroy(world, wx, y, wz, old.meta);
        }
        put(x, y, z, state);
        if (other) {
            old.block.breakBlock(world, wx, y, wz, old.block, old.meta);
        }
        TileEntity entity = (TileEntity) chunkTileEntityMap.get(new ChunkPosition(x, y, z));
        if (whole && entity != null && entity.shouldRefresh(old.block, state.block, old.meta, state.meta, world, wx, y, wz)) {
            world.removeTileEntity(wx, y, wz);
        }
        // The same block in another state, told to nobody: newer versions would still ask its neighbours (16: not).
        int flags = other || (world.flags & 1) != 0 ? world.flags : world.flags | 16;
        if (!Ops.set(world, new At(wx, y, wz), state, flags)) {
            read[y >> 4] = NEVER;
            return false;
        }
        if (getBlock(x, y, z) != state.block) {
            return true; // what heard of it changed it again
        }
        boolean tile = state.block.hasTileEntity(state.meta);
        if (other && (!world.captureBlockSnapshots || tile)) {
            state.block.onBlockAdded(world, wx, y, wz);
        }
        if (tile && !Names.vanilla(state.block)) {
            entity = getBlockTileEntityInChunk(x, y, z);
            if (entity != null) {
                entity.updateContainingBlockInfo();
                entity.blockMetadata = state.meta;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    Collection<TileEntity> tiles() {
        return chunkTileEntityMap.values();
    }

    TileEntity tile(At pos) {
        return (TileEntity) chunkTileEntityMap.get(new ChunkPosition(pos.x() & 15, pos.y(), pos.z() & 15));
    }

    /** A vanilla block's is read from Horizon's; one whose block Horizon took away goes, as if it had been broken here. */
    @Override
    public TileEntity getBlockTileEntityInChunk(int x, int y, int z) {
        BridgeWorld world = (BridgeWorld) worldObj;
        State state = state(x, y, z);
        TileEntity had = (TileEntity) chunkTileEntityMap.get(new ChunkPosition(x, y, z));
        if (had != null && missing != BridgeWorld.epoch) {
            world.check(had, state);
        }
        if (Names.vanilla(state.block)) {
            return state.block == net.minecraft.init.Blocks.bedrock ? Storages.at(world, xPosition << 4 | x, y, zPosition << 4 | z)
                    : world.vanilla(new At(xPosition << 4 | x, y, zPosition << 4 | z), state);
        }
        return super.getBlockTileEntityInChunk(x, y, z);
    }

    @Override
    public TileEntity getTileEntityUnsafe(int x, int y, int z) {
        return getBlockTileEntityInChunk(x, y, z);
    }

    // --- light and height ---

    private int[] light(int x, int y, int z) {
        return ((BridgeWorld) worldObj).light(new At(xPosition << 4 | x & 15, y, zPosition << 4 | z & 15));
    }

    @Override
    public int getSavedLightValue(EnumSkyBlock kind, int x, int y, int z) {
        return light(x, y, z)[kind == EnumSkyBlock.Sky ? 1 : 0];
    }

    @Override
    public int getBlockLightValue(int x, int y, int z, int less) {
        int[] light = light(x, y, z);
        return Math.max(light[0], light[1] - less);
    }

    @Override
    public void setLightValue(EnumSkyBlock kind, int x, int y, int z, int value) {
    }

    /** The first free height as this game works it out, from the blocks: a chunk being made has no heights to ask Horizon for, and gets new blocks as it is. */
    private int ground(int x, int z) {
        for (int y = 15; y >= 0; y--) {
            ExtendedBlockStorage section = section(y);
            for (int i = 15; i >= 0 && !section.isEmpty(); i--) {
                if (section.getBlockByExtId(x & 15, i, z & 15).getLightOpacity() != 0) {
                    return (y << 4) + i + 1;
                }
            }
        }
        return 0;
    }

    @Override
    public int getHeightValue(int x, int z) {
        if (Generation.writes != null) {
            return ground(x, z);
        }
        if (heights == null || old(HEIGHTS)) {
            int[] now = Ops.heights((BridgeWorld) worldObj, xPosition, zPosition);
            if (now == null) {
                return 0;
            }
            heights = now;
            done(HEIGHTS);
        }
        return heights[(z & 15) << 4 | x & 15];
    }

    @Override
    public boolean canBlockSeeTheSky(int x, int y, int z) {
        return y >= getHeightValue(x, z);
    }

    @Override
    public int getPrecipitationHeight(int x, int z) {
        return getHeightValue(x, z);
    }

    @Override
    public int getTopFilledSegment() {
        int top = 0;
        for (int i = 0; i < 256; i++) {
            top = Math.max(top, getHeightValue(i & 15, i >> 4));
        }
        return Math.max(0, top - 1) >> 4 << 4;
    }

    @Override
    public BiomeGenBase getBiomeGenForWorldCoords(int x, int z, WorldChunkManager manager) {
        return ((BridgeWorld) worldObj).biome((xPosition << 4) + (x & 15), (zPosition << 4) + (z & 15));
    }

    @Override
    public void generateSkylightMap() {
    }

    @Override
    public void func_150809_p() {
    }
}
