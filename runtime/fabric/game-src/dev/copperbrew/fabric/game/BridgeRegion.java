package dev.copperbrew.fabric.game;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

import java.util.List;
import java.util.function.Predicate;

/**
 * The world a feature generates in, as Minecraft hands it one: a {@link WorldGenRegion} around
 * the chunk being decorated (mods' features may check for one, or ask for its centre). Every read
 * and write goes to the {@link BridgeLevel}, and from there to the region Horizon is generating;
 * Horizon refuses writes outside it. Entities, sounds and particles are left out: world
 * generation adds none through the bridge yet. Light reads as dark, as in chunks still being
 * generated.
 *
 * Allocated without its constructor, so none of WorldGenRegion's own fields are set; every method
 * that would read them is overridden.
 */
final class BridgeRegion extends WorldGenRegion {
    private BridgeLevel world;
    private ChunkPos center;
    private RandomSource random;
    private LevelLightEngine light;
    /** The chunks around one whose terrain is being made, which Horizon does not have yet; null for a feature's region. */
    java.util.function.BiFunction<Integer, Integer, ChunkAccess> making;

    private BridgeRegion() {
        super(null, null, null, null);
    }

    static BridgeRegion create(BridgeLevel world, BlockPos origin, RandomSource random) {
        BridgeRegion region;
        try {
            region = Allocate.instance(BridgeRegion.class);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("no stand-in region", e);
        }
        region.world = world;
        region.center = ChunkPos.containing(origin);
        region.random = random;
        region.light = new LevelLightEngine(world.getChunkSource(), false, false);
        // The step and bounds of Minecraft's own features step, which mods' features may read.
        var step = net.minecraft.world.level.chunk.status.ChunkPyramid.GENERATION_PYRAMID
                .getStepTo(net.minecraft.world.level.chunk.status.ChunkStatus.FEATURES);
        try {
            BridgeClient.set(WorldGenRegion.class, region, "generatingStep", step);
            BridgeClient.set(WorldGenRegion.class, region, "centerChunkX", region.center.x());
            BridgeClient.set(WorldGenRegion.class, region, "centerChunkZ", region.center.z());
            BridgeClient.set(WorldGenRegion.class, region, "writeRadius", step.blockStateWriteRadius());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("stand-in region not set up", e);
        }
        return region;
    }

    @Override
    public long getGameTime() {
        // A chunk being generated has no game time of its own; Horizon schedules the updates.
        return 0;
    }

    // Later updates a feature asks for go to the level, and from there to Horizon.
    @Override
    public void scheduleTick(BlockPos pos, net.minecraft.world.level.block.Block block, int delay, net.minecraft.world.ticks.TickPriority priority) {
        world.scheduleTick(pos, block, delay, priority);
    }

    @Override
    public void scheduleTick(BlockPos pos, net.minecraft.world.level.block.Block block, int delay) {
        world.scheduleTick(pos, block, delay);
    }

    @Override
    public void scheduleTick(BlockPos pos, net.minecraft.world.level.material.Fluid fluid, int delay, net.minecraft.world.ticks.TickPriority priority) {
        world.scheduleTick(pos, fluid, delay, priority);
    }

    @Override
    public void scheduleTick(BlockPos pos, net.minecraft.world.level.material.Fluid fluid, int delay) {
        world.scheduleTick(pos, fluid, delay);
    }

    @Override
    public boolean isOldChunkAround(ChunkPos pos, int range) {
        return false;
    }

    @Override
    public ChunkPos getCenter() {
        return center;
    }

    @Override
    public void setCurrentlyGenerating(java.util.function.Supplier<String> currentlyGenerating) {
    }

    @Override
    public ChunkAccess getChunk(int x, int z) {
        return making != null ? making.apply(x, z) : world.getChunkSource().getChunkNow(x, z);
    }

    @Override
    public ChunkAccess getChunk(int x, int z, net.minecraft.world.level.chunk.status.ChunkStatus status, boolean load) {
        return getChunk(x, z);
    }

    @Override
    public boolean hasChunk(int x, int z) {
        return true;
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        return making != null ? getChunk(pos.getX() >> 4, pos.getZ() >> 4).getBlockState(pos) : world.getBlockState(pos);
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return world.getFluidState(pos);
    }

    @Override
    public net.minecraft.world.entity.player.Player getNearestPlayer(double x, double y, double z, double distance, Predicate<Entity> predicate) {
        return null;
    }

    @Override
    public int getSkyDarken() {
        return 0;
    }

    @Override
    public net.minecraft.world.level.biome.BiomeManager getBiomeManager() {
        // In a mod's dimension, its biomes as its own biome source places them.
        var biomes = BridgeDimensions.currentBiomes();
        if (biomes == null) {
            biomes = BridgeDimensions.vanillaBiomes(BridgeDimensions.requestedDimension(), BridgeLevel.seed);
        }
        return biomes != null ? biomes : world.getBiomeManager();
    }

    @Override
    public net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> getUncachedNoiseBiome(int x, int y, int z) {
        // The level's biome lookup (a mod dimension's own source, or Horizon's world): the bridge
        // keeps no cache of its own to bypass.
        return getBiomeManager().getNoiseBiomeAtQuart(x, y, z);
    }

    @Override
    public LevelLightEngine getLightEngine() {
        return light;
    }

    @Override
    public boolean destroyBlock(BlockPos pos, boolean drop, Entity breaker, int recursionLeft) {
        return world.getBlockState(pos).isAir() ? false : setBlock(pos, getFluidState(pos).createLegacyBlock(), 3, recursionLeft);
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos pos) {
        return world.getBlockEntity(pos);
    }

    @Override
    public boolean isWithinWriteZone(BlockPos pos) {
        return true;
    }

    @Override
    public boolean ensureCanWrite(BlockPos pos) {
        return true;
    }

    @Override
    public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursionLeft) {
        return world.setBlock(pos, state, flags, recursionLeft);
    }

    @Override
    public boolean addFreshEntity(Entity entity) {
        // World generation runs off the server's tick: an item waits for its next tick like the rest.
        return world.addFreshEntity(entity);
    }

    @Override
    public boolean removeBlock(BlockPos pos, boolean moved) {
        return setBlock(pos, getFluidState(pos).createLegacyBlock(), 3, 512);
    }

    @Override
    public net.minecraft.world.level.border.WorldBorder getWorldBorder() {
        return world.getWorldBorder();
    }

    @Override
    public boolean isClientSide() {
        return false;
    }

    @Override
    public ServerLevel getLevel() {
        return world;
    }

    @Override
    public net.minecraft.core.RegistryAccess registryAccess() {
        return world.registryAccess();
    }

    @Override
    public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
        return world.enabledFeatures();
    }

    @Override
    public net.minecraft.world.level.storage.LevelData getLevelData() {
        return world.getLevelData();
    }

    @Override
    public net.minecraft.world.DifficultyInstance getCurrentDifficultyAt(BlockPos pos) {
        return world.getCurrentDifficultyAt(pos);
    }

    @Override
    public net.minecraft.server.MinecraftServer getServer() {
        return world.getServer();
    }

    @Override
    public net.minecraft.world.level.chunk.ChunkSource getChunkSource() {
        return world.getChunkSource();
    }

    @Override
    public long getSeed() {
        return world.getSeed();
    }

    @Override
    public net.minecraft.world.ticks.LevelTickAccess<net.minecraft.world.level.block.Block> getBlockTicks() {
        return net.minecraft.world.ticks.BlackholeTickAccess.emptyLevelList();
    }

    @Override
    public net.minecraft.world.ticks.LevelTickAccess<net.minecraft.world.level.material.Fluid> getFluidTicks() {
        return net.minecraft.world.ticks.BlackholeTickAccess.emptyLevelList();
    }

    @Override
    public int getSeaLevel() {
        return world.getSeaLevel();
    }

    @Override
    public RandomSource getRandom() {
        return random;
    }

    @Override
    public int getHeight(Heightmap.Types type, int x, int z) {
        return world.getHeight(type, x, z);
    }

    @Override
    public void playSound(Entity entity, BlockPos pos, net.minecraft.sounds.SoundEvent sound, net.minecraft.sounds.SoundSource source, float volume, float pitch) {
    }

    @Override
    public void addParticle(net.minecraft.core.particles.ParticleOptions particle, double x, double y, double z, double dx, double dy, double dz) {
    }

    @Override
    public void levelEvent(Entity entity, int type, BlockPos pos, int data) {
    }

    @Override
    public void gameEvent(net.minecraft.core.Holder<net.minecraft.world.level.gameevent.GameEvent> event, net.minecraft.world.phys.Vec3 at, net.minecraft.world.level.gameevent.GameEvent.Context context) {
    }

    @Override
    public net.minecraft.world.level.dimension.DimensionType dimensionType() {
        return world.dimensionType();
    }

    @Override
    public boolean isStateAtPosition(BlockPos pos, Predicate<BlockState> predicate) {
        return predicate.test(getBlockState(pos));
    }

    @Override
    public boolean isFluidAtPosition(BlockPos pos, Predicate<FluidState> predicate) {
        return predicate.test(getFluidState(pos));
    }

    @Override
    public <T extends Entity> List<T> getEntities(net.minecraft.world.level.entity.EntityTypeTest<Entity, T> type, net.minecraft.world.phys.AABB box, Predicate<? super T> predicate) {
        return List.of();
    }

    @Override
    public List<Entity> getEntities(Entity except, net.minecraft.world.phys.AABB box, Predicate<? super Entity> predicate) {
        return List.of();
    }

    @Override
    public List<net.minecraft.world.entity.player.Player> players() {
        return List.of();
    }

    @Override
    public int getMinY() {
        return world.getMinY();
    }

    @Override
    public int getHeight() {
        return world.getHeight();
    }

    @Override
    public long nextSubTickCount() {
        return 0;
    }

    @Override
    public net.minecraft.world.attribute.EnvironmentAttributeReader environmentAttributes() {
        return world.environmentAttributes();
    }
}
