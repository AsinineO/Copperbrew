package dev.copperbrew.old.game;

import java.util.Arrays;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.EnumSkyBlock;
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
        setTerrainPopulated(true);
        setLightPopulated(true);
        loaded = true;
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
            ExtendedBlockStorage now = missing == BridgeWorld.epoch ? null : Ops.section((BridgeWorld) world, x, index, z);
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

    @Override
    public IBlockState getBlockState(int x, int y, int z) {
        return y < 0 || y > 255 ? Blocks.AIR.getDefaultState() : section(y >> 4).get(x & 15, y & 15, z & 15);
    }

    @Override
    public ExtendedBlockStorage[] getBlockStorageArray() {
        for (int i = 0; i < storageArrays.length; i++) {
            section(i);
        }
        return storageArrays;
    }

    /** For this request only: Horizon is about to make it so. */
    void pretend(BlockPos pos, IBlockState state) {
        if (pos.getY() >= 0 && pos.getY() < 256) {
            section(pos.getY() >> 4).set(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, state);
            stale[pos.getY() >> 4] = true;
        }
    }

    /** As Minecraft's own does it, with Horizon's world written where the light would be worked out. */
    @Override
    public IBlockState setBlockState(BlockPos pos, IBlockState state) {
        BridgeWorld world = (BridgeWorld) this.world;
        IBlockState old = getBlockState(pos);
        if (old == state || pos.getY() < 0 || pos.getY() > 255) {
            return null;
        }
        section(pos.getY() >> 4).set(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, state);
        boolean other = old.getBlock() != state.getBlock();
        if (other) {
            old.getBlock().breakBlock(world, pos, old);
        }
        TileEntity entity = tileEntities.get(pos);
        if (entity != null && entity.shouldRefresh(world, pos, old, state)) {
            world.removeTileEntity(pos);
        }
        // The same block in another state, told to nobody: newer versions would still ask its neighbours (16: not).
        int flags = other || (world.flags & 1) != 0 ? world.flags : world.flags | 16;
        if (!Ops.set(world, pos, world.actual(pos, state), flags)) {
            read[pos.getY() >> 4] = NEVER;
            return null;
        }
        if (getBlockState(pos).getBlock() != state.getBlock()) {
            return old; // what heard of it changed it again
        }
        if (other && (!world.captureBlockSnapshots || state.getBlock().hasTileEntity(state))) {
            state.getBlock().onBlockAdded(world, pos, state);
        }
        if (state.getBlock().hasTileEntity(state) && !Names.vanilla(state.getBlock().getRegistryName())) {
            entity = getTileEntity(pos, EnumCreateEntityType.CHECK);
            if (entity == null) {
                world.setTileEntity(pos, state.getBlock().createTileEntity(world, state));
            } else {
                entity.updateContainingBlockInfo();
            }
        }
        world.refresh(pos);
        return old;
    }

    /** A vanilla block's is read from Horizon's; one whose block Horizon took away goes, as if it had been broken here. */
    @Override
    public TileEntity getTileEntity(BlockPos pos, EnumCreateEntityType how) {
        BridgeWorld world = (BridgeWorld) this.world;
        IBlockState state = getBlockState(pos);
        TileEntity had = tileEntities.get(pos);
        if (had != null && missing != BridgeWorld.epoch) {
            world.check(had, state);
        }
        if (Names.vanilla(state.getBlock().getRegistryName())) {
            return state.getBlock() == net.minecraft.init.Blocks.BEDROCK ? Storages.at(world, pos) : world.vanilla(pos, state);
        }
        return super.getTileEntity(pos, how);
    }

    // --- light and height ---

    @Override
    public int getLightFor(EnumSkyBlock kind, BlockPos pos) {
        return ((BridgeWorld) world).light(pos)[kind == EnumSkyBlock.SKY ? 1 : 0];
    }

    @Override
    public int getLightSubtracted(BlockPos pos, int less) {
        int[] light = ((BridgeWorld) world).light(pos);
        return Math.max(light[0], light[1] - less);
    }

    @Override
    public void setLightFor(EnumSkyBlock kind, BlockPos pos, int value) {
    }

    /** The first free height as this game works it out, from the blocks: a chunk being made has no heights to ask Horizon for, and gets new blocks as it is. */
    private int ground(int x, int z) {
        for (int y = 15; y >= 0; y--) {
            ExtendedBlockStorage section = section(y);
            for (int i = 15; i >= 0 && !section.isEmpty(); i--) {
                if (section.get(x & 15, i, z & 15).getLightOpacity() != 0) {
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
            int[] now = Ops.heights((BridgeWorld) world, this.x, this.z);
            if (now == null) {
                return 0;
            }
            heights = now;
            done(HEIGHTS);
        }
        return heights[(z & 15) << 4 | x & 15];
    }

    @Override
    public int getHeight(BlockPos pos) {
        return getHeightValue(pos.getX() & 15, pos.getZ() & 15);
    }

    @Override
    public boolean canSeeSky(BlockPos pos) {
        return pos.getY() >= getHeight(pos);
    }

    @Override
    public BlockPos getPrecipitationHeight(BlockPos pos) {
        return new BlockPos(pos.getX(), getHeight(pos), pos.getZ());
    }

    @Override
    public void generateSkylightMap() {
    }

    @Override
    public void checkLight() {
    }
}
