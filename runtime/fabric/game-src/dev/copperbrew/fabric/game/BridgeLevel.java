package dev.copperbrew.fabric.game;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.redstone.Orientation;

/**
 * A server level whose blocks are Horizon's: the Minecraft object a mod's code receives where
 * Minecraft would pass its {@code ServerLevel}. Block reads and writes go to Horizon over the
 * bridge; the mods' block entities live here, one per position, created by their block as
 * Minecraft does.
 *
 * <p>It is never constructed: {@link #create} allocates it without running {@code ServerLevel}'s
 * constructor, so every field Minecraft's own level code reads is empty. Each method a mod calls
 * must therefore be answered here; one that is not fails with the exception that names it, which
 * the bridge reports.
 */
public class BridgeLevel extends ServerLevel {
    private Bridge bridge;
    private Map<BlockPos, BlockEntity> blockEntities;

    /**
     * The loaders' own level methods that forget what mods remember of a place (Fabric's API caches, NeoForge's
     * capability caches): Minecraft's chunk calls them as a block entity comes or goes.
     */
    private static final java.lang.reflect.Method[] FORGET = java.util.Arrays.stream(net.minecraft.server.level.ServerLevel.class.getMethods())
            .filter(m -> (m.getName().equals("invalidateCapabilities") || m.getName().equals("fabric_invalidateCache"))
                    && java.util.Arrays.equals(m.getParameterTypes(), new Class<?>[] {BlockPos.class})).toArray(java.lang.reflect.Method[]::new);

    private final class BlockEntities extends java.util.HashMap<BlockPos, BlockEntity> {
        @Override
        public BlockEntity put(BlockPos pos, BlockEntity entity) {
            BlockEntity old = super.put(pos, entity);
            forget(pos);
            return old;
        }

        @Override
        public BlockEntity remove(Object pos) {
            BlockEntity old = super.remove(pos);
            if (old != null) {
                forget((BlockPos) pos);
            }
            return old;
        }

        /** Something beside a block changed: another engine's storage may have come or gone there. */
        private void around(BlockPos pos) {
            for (var side : net.minecraft.core.Direction.values()) {
                Storages.gone(pos.relative(side));
                forget(pos.relative(side));
            }
        }

        private void forget(BlockPos pos) {
            for (var method : FORGET) {
                try {
                    method.invoke(BridgeLevel.this, pos);
                } catch (ReflectiveOperationException e) {
                    System.err.println("Copperbrew: what mods remember of " + pos + " was not forgotten: " + (e.getCause() == null ? e : e.getCause()));
                }
            }
        }
    }
    private RandomSource random;
    private BridgeChunks chunks;
    private net.minecraft.world.level.storage.PrimaryLevelData data;

    /** A server tick of the mods' creatures: the world's clock moves on. */
    void ticked(com.google.gson.JsonObject request) {
        if (!request.has("game_time") || request.get("game_time").isJsonNull()) {
            data.setGameTime(data.getGameTime() + 1);
            return;
        }
        data.setGameTime(request.get("game_time").getAsLong());
        BridgeServer server = BridgeServer.current();
        var weather = request.getAsJsonArray("weather");
        setRainLevel(weather.get(0).getAsFloat());
        setThunderLevel(weather.get(1).getAsFloat());
        server.weather(isRaining(), isThundering());
        server.clock(registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.WORLD_CLOCK)
                .getOrThrow(net.minecraft.world.clock.WorldClocks.OVERWORLD), request.get("day_time").getAsLong());
        if (!request.get("clock_time").isJsonNull()) {
            dimensionType().defaultClock().ifPresent(clock -> server.clock(clock, request.get("clock_time").getAsLong()));
        }
        environmentAttributes().invalidateTickCache();
        updateSkyBrightness();
    }

    private BridgeLevel(BridgeServer server, net.minecraft.world.level.storage.ServerLevelData data) throws java.io.IOException {
        super(server, Runnable::run, server.levelStorage(), data, Level.OVERWORLD,
                flat().dimensions().get(net.minecraft.world.level.dimension.LevelStem.OVERWORLD), false, 0L, java.util.List.of(), false);
    }

    /** A flat world's generator: a level needs one, and Horizon makes the terrain. */
    static net.minecraft.world.level.levelgen.WorldDimensions flat() {
        return HorizonExport.registries().lookupOrThrow(net.minecraft.core.registries.Registries.WORLD_PRESET)
                .getOrThrow(net.minecraft.world.level.levelgen.presets.WorldPresets.FLAT).value()
                .createWorldDimensions();
    }

    /**
     * Minecraft's own constructor runs, so the level holds all a server's does, with what the mods'
     * mixins add there; the parts Horizon stands in for are put in after. Where a mod's code stops
     * the constructor, a bare one does.
     */
    private static BridgeLevel make(BridgeServer server, net.minecraft.world.level.storage.ServerLevelData data)
            throws ReflectiveOperationException {
        try {
            return new BridgeLevel(server, data);
        } catch (java.io.IOException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the level was not constructed, a bare one is used: " + e);
            for (Throwable t = e; t != null; t = t.getCause()) {
                for (int i = 0; i < Math.min(12, t.getStackTrace().length); i++) {
                    System.err.println("    at " + t.getStackTrace()[i]);
                }
            }
            return Allocate.instance(BridgeLevel.class);
        }
    }

    static BridgeLevel create(Bridge bridge, BridgeServer server) throws ReflectiveOperationException {
        // The world's data: its time, difficulty and weather, which mobs' goals read.
        var data = new net.minecraft.world.level.storage.PrimaryLevelData(new net.minecraft.world.level.LevelSettings("copperbrew",
                net.minecraft.world.level.GameType.SURVIVAL, net.minecraft.world.level.LevelSettings.DifficultySettings.DEFAULT, true,
                net.minecraft.world.level.WorldDataConfiguration.DEFAULT), net.minecraft.world.level.storage.PrimaryLevelData.SpecialWorldProperty.NONE,
                com.mojang.serialization.Lifecycle.stable());
        BridgeLevel level = make(server, data);
        level.data = data;
        level.chunks = BridgeChunks.create(level);
        var field = ServerLevel.class.getDeclaredField("chunkSource");
        field.setAccessible(true);
        field.set(level, level.chunks);
        level.bridge = bridge;
        try {
            // NeoForge's cache of the capabilities mods look up on blocks (it adds the field).
            var holder = ServerLevel.class.getDeclaredField("capListenerHolder");
            holder.setAccessible(true);
            holder.set(level, holder.getType().getConstructor().newInstance());
        } catch (NoSuchFieldException notNeoForge) {
            // Fabric
        }
        level.blockEntities = level.new BlockEntities();
        level.savedBlockEntities = new HashMap<>();
        level.blockEntityDimension = new HashMap<>();
        level.horizons = new HashMap<>();
        level.random = RandomSource.create();
        // The overworld's dimension type (its floor, height and light), from the loaded data, and
        // its key: features read the level's height limits.
        var dimensionType = Level.class.getDeclaredField("dimensionTypeRegistration");
        dimensionType.setAccessible(true);
        dimensionType.set(level, HorizonExport.registries()
                .lookupOrThrow(net.minecraft.core.registries.Registries.DIMENSION_TYPE)
                .getOrThrow(net.minecraft.world.level.dimension.BuiltinDimensionTypes.OVERWORLD));
        var dimension = Level.class.getDeclaredField("dimension");
        dimension.setAccessible(true);
        if (dimension.get(level) == null) {
            dimension.set(level, Level.OVERWORLD);
        }
        var levelData = Level.class.getDeclaredField("levelData");
        levelData.setAccessible(true);
        levelData.set(level, level.data);
        var serverData = ServerLevel.class.getDeclaredField("serverLevelData");
        serverData.setAccessible(true);
        serverData.set(level, level.data);
        var damage = Level.class.getDeclaredField("damageSources");
        damage.setAccessible(true);
        damage.set(level, new net.minecraft.world.damagesource.DamageSources(HorizonExport.registries()));
        try {
            var parts = ServerLevel.class.getDeclaredField("dragonParts");
            parts.setAccessible(true);
            parts.set(level, new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>());
        } catch (NoSuchFieldException absent) {
            // A loader whose levels keep no such map.
        }
        Allocate.fill(level, null);
        return level;
    }

    /** A chest's lid, a bell's ring: at once, where a server waits for the end of its tick. */
    @Override
    public void blockEvent(BlockPos pos, Block block, int what, int with) {
        BlockState state = getBlockState(pos);
        if (state.is(block)) {
            state.triggerEvent(this, pos, what, with);
        }
    }

    /** The world's difficulty, as Horizon's last creature tick named it. */
    static volatile net.minecraft.world.Difficulty difficulty = net.minecraft.world.Difficulty.NORMAL;

    @Override
    public long getGameTime() {
        return data.getGameTime();
    }

    @Override
    public net.minecraft.world.Difficulty getDifficulty() {
        return difficulty;
    }

    @Override
    public net.minecraft.world.DifficultyInstance getCurrentDifficultyAt(BlockPos pos) {
        // The world's age and the chunk's time lived in are Horizon's: a new world's, half a moon.
        return new net.minecraft.world.DifficultyInstance(difficulty, 0L, 0L, 0.5f);
    }

    /** The players of the dimension whose creatures tick (the mods' creatures look for them). */
    @Override
    public java.util.List<net.minecraft.server.level.ServerPlayer> players() {
        return java.util.List.copyOf(BridgeCreatures.players());
    }

    /**
     * A game event (a step, a hit) the mods' creatures make: vibration listeners such as sculk are
     * Horizon's, which does not hear them yet.
     */
    @Override
    public void gameEvent(net.minecraft.core.Holder<net.minecraft.world.level.gameevent.GameEvent> event,
            net.minecraft.world.phys.Vec3 pos, net.minecraft.world.level.gameevent.GameEvent.Context context) {
    }

    /** Particles the mods' code sends to the players near them: Horizon shows them. */
    @Override
    public <T extends net.minecraft.core.particles.ParticleOptions> int sendParticles(T particle, boolean overrideLimiter,
            boolean alwaysShow, double x, double y, double z, int count, double dx, double dy, double dz, double speed,
            double ignoredX, double ignoredY,
            net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket.RandomizationType randomization) {
        bridge.askingIn(elsewhere, () -> { bridge.particles(particle, overrideLimiter || alwaysShow, x, y, z, count, dx, dy, dz, speed); return null; });
        return 1;
    }

    @Override
    public <T extends net.minecraft.core.particles.ParticleOptions> boolean sendParticles(net.minecraft.server.level.ServerPlayer player,
            T particle, boolean overrideLimiter, boolean alwaysShow, double x, double y, double z, int count,
            double dx, double dy, double dz, double speed) {
        bridge.askingIn(elsewhere, () -> { bridge.particles(particle, overrideLimiter || alwaysShow, x, y, z, count, dx, dy, dz, speed); return null; });
        return true;
    }

    @Override
    public void levelEvent(net.minecraft.world.entity.Entity except, int type, BlockPos pos, int data) {
        bridge.askingIn(elsewhere, () -> { bridge.levelEvent(type, pos, data); return null; });
    }

    @Override
    public void broadcastEntityEvent(net.minecraft.world.entity.Entity entity, byte event) {
        bridge.askingIn(elsewhere, () -> { bridge.entityEvent(entity, event); return null; });
        Mirrors.event(entity, event);
    }

    /** The hurt animation's packet: the body's own hurt shows it in Horizon. */
    @Override
    public void broadcastDamageEvent(net.minecraft.world.entity.Entity entity, net.minecraft.world.damagesource.DamageSource source) {
    }

    @Override
    public net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> getUncachedNoiseBiome(int x, int y, int z) {
        var biomes = biomes();
        // A mod dimension's own source; else the biome Horizon's chunk holds there.
        return biomes != null ? biomes.getNoiseBiomeAtQuart(x, y, z) : getNoiseBiome(x, y, z);
    }

    /** A twin stands where Horizon ticks its body, so where entities tick. */
    @Override
    public boolean shouldTickBlocksAt(long chunk) {
        return getChunkSource().hasChunk((int) chunk, (int) (chunk >> 32));
    }

    @Override
    public boolean isPositionEntityTicking(BlockPos pos) {
        return true;
    }

    /** In a mod dimension, its biomes; else the level's own. */
    @Override
    public net.minecraft.world.level.biome.BiomeManager getBiomeManager() {
        var biomes = biomes();
        return biomes != null ? biomes : super.getBiomeManager();
    }

    /** The world's seed, as Horizon's requests name it (world generation asks with it). */
    static volatile long seed;

    @Override
    public long getSeed() {
        return seed;
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        // Read from a copy of the block's section, fetched once per request in one question and
        // kept current with the request's own writes.
        if (isOutsideBuildHeight(pos.getY())) {
            return net.minecraft.world.level.block.Blocks.VOID_AIR.defaultBlockState();
        }
        if (alreadyState != null && pos.equals(alreadyPos)) {
            return alreadyState;
        }
        net.minecraft.world.level.chunk.LevelChunk chunk = chunks.getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        return chunk.getSection(getSectionIndex(pos.getY())).getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
    }

    private BlockPos alreadyPos;
    private BlockState alreadyState;

    /** For this request: what a block is becoming, where Horizon tells its neighbours before its world shows it. */
    void already(BlockPos pos, BlockState state) {
        alreadyPos = pos;
        alreadyState = state;
    }

    Bridge bridge() {
        return bridge;
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return getBlockState(pos).getFluidState();
    }

    @Override
    public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursionLeft) {
        BlockState old = getBlockState(pos);
        alreadyState = null;
        if (old == state) {
            return false;
        }
        if (old.getBlock() != state.getBlock() || !state.hasBlockEntity()) {
            blockEntities.remove(pos.immutable());
        }
        boolean changed = bridge.askingIn(elsewhere, () -> bridge.setBlock(pos, state, flags));
        if (changed) {
            BridgePoi.of(dimension().identifier().toString()).changed(pos, state);
        }
        // Horizon may have refused the write or changed it: then the copy is forgotten.
        chunks.written(pos, changed ? state : null);
        return changed;
    }

    /** Entities the mods' code adds go to Horizon, which runs the world's entities. */
    @Override
    public boolean addFreshEntity(net.minecraft.world.entity.Entity entity) {
        bridge.askingIn(elsewhere, () -> { bridge.spawnEntity(entity); return null; });
        return true;
    }

    /** Vanilla block entities the mods' code made or changed in this request. */
    private java.util.Set<BlockPos> touched;

    @Override
    public void blockEntityChanged(BlockPos pos) {
        touchedSet().add(pos.immutable());
    }

    private java.util.Set<BlockPos> touchedSet() {
        if (touched == null) {
            touched = new java.util.HashSet<>();
        }
        return touched;
    }

    /**
     * Horizon runs vanilla blocks: the data the mods' code gave a vanilla block entity (a
     * beehive's bees, a chest's loot) goes to Horizon's copy, and Copperbrew's is dropped.
     */
    void sendVanillaBlockEntities(Bridge bridge) {
        Storages.flush();
        if (touched == null || touched.isEmpty()) {
            return;
        }
        for (BlockPos pos : touched) {
            BlockEntity entity = blockEntities.get(pos);
            if (entity == null) {
                continue;
            }
            var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType());
            if (type != null && "minecraft".equals(type.getNamespace())) {
                var data = entity.saveWithoutMetadata(registryAccess());
                // Only what the mods' code changed: a chest it just looked into stays as it is.
                if (!data.equals(horizons.get(pos))) {
                    bridge.sendBlockData(blockEntityDimension.get(pos), pos, entity.getBlockState().getBlock(), data);
                }
                blockEntities.remove(pos);
                blockEntityDimension.remove(pos);
            }
        }
        touched.clear();
        horizons.clear();
    }

    /** Minecraft's default feature flags (Horizon's world runs the release features). */
    @Override
    public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
        return net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS;
    }

    /** The game rules mods' code reads: vanilla's defaults (Horizon's own are not bridged yet). */
    @Override
    public net.minecraft.world.level.gamerules.GameRules getGameRules() {
        if (gameRules == null) {
            gameRules = new net.minecraft.world.level.gamerules.GameRules(net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS);
        }
        return gameRules;
    }

    private net.minecraft.world.level.gamerules.GameRules gameRules;

    private net.minecraft.world.level.StructureManager structures;

    /** The structures at a place, as Horizon made them. */
    @Override
    public net.minecraft.world.level.StructureManager structureManager() {
        var making = BridgeDimensions.currentStructures();
        if (making != null) {
            return making;
        }
        if (structures == null) {
            structures = new HorizonStructures(this);
        }
        return structures;
    }

    java.util.List<String> structuresAt(BlockPos pos, boolean piece) {
        return bridge.askingIn(elsewhere, () -> bridge.structuresAt(pos, piece));
    }

    private net.minecraft.world.level.lighting.LevelLightEngine lightEngine;

    /** For code that reads light from the engine and not the level: Horizon's too. */
    @Override
    public net.minecraft.world.level.lighting.LevelLightEngine getLightEngine() {
        if (lightEngine == null) {
            lightEngine = new HorizonLight(this);
        }
        return lightEngine;
    }

    private static final class HorizonLight extends net.minecraft.world.level.lighting.LevelLightEngine {
        private final BridgeLevel level;

        HorizonLight(BridgeLevel level) {
            super(level.chunks, false, false);
            this.level = level;
        }

        @Override
        public int getRawBrightness(BlockPos pos, int skyDarken) {
            return level.getRawBrightness(pos, skyDarken);
        }

        @Override
        public net.minecraft.world.level.lighting.LayerLightEventListener getLayerListener(net.minecraft.world.level.LightLayer layer) {
            var none = super.getLayerListener(layer);
            return new net.minecraft.world.level.lighting.LayerLightEventListener() {
                @Override
                public int getLightValue(BlockPos pos) {
                    return level.getBrightness(layer, pos);
                }

                @Override
                public net.minecraft.world.level.chunk.DataLayer getDataLayerData(net.minecraft.core.SectionPos pos) {
                    return none.getDataLayerData(pos);
                }

                @Override
                public void checkBlock(BlockPos pos) {
                }

                @Override
                public boolean hasLightWork() {
                    return false;
                }

                @Override
                public int runLightUpdates() {
                    return 0;
                }

                @Override
                public void updateSectionStatus(net.minecraft.core.SectionPos pos, boolean empty) {
                }

                @Override
                public void setLightEnabled(net.minecraft.world.level.ChunkPos pos, boolean enabled) {
                }

                @Override
                public void propagateLightSources(net.minecraft.world.level.ChunkPos pos) {
                }
            };
        }
    }

    // Light comes from Horizon; where it can't say, full daylight and no block light.
    @Override
    public int getBrightness(net.minecraft.world.level.LightLayer layer, BlockPos pos) {
        int[] light = bridge.askingIn(elsewhere, () -> bridge.light(pos));
        if (light == null) {
            return layer == net.minecraft.world.level.LightLayer.SKY ? 15 : 0;
        }
        return layer == net.minecraft.world.level.LightLayer.SKY ? light[1] : light[0];
    }

    @Override
    public int getRawBrightness(BlockPos pos, int skyDarken) {
        int[] light = bridge.askingIn(elsewhere, () -> bridge.light(pos));
        if (light == null) {
            return 15 - skyDarken;
        }
        return Math.max(light[0], light[1] - skyDarken);
    }

    @Override
    public int getHeight(net.minecraft.world.level.levelgen.Heightmap.Types type, int x, int z) {
        BridgeChunk chunk = (BridgeChunk) chunks.getChunkNow(x >> 4, z >> 4);
        int[] known = chunk == null ? null : chunk.heights.get(type);
        long key = net.minecraft.world.level.ChunkPos.pack(x >> 4, z >> 4);
        if (known == null && HEIGHTLESS.getOrDefault(dimension(), new it.unimi.dsi.fastutil.longs.LongOpenHashSet()).contains(key)) {
            return getMinY(); // unknown
        }
        return known != null ? known[(x & 15) + (z & 15) * 16] : bridge.askingIn(elsewhere,
                () -> bridge.height(type, x, z, getMinY(), all -> {
                    if (chunk != null) {
                        chunk.heights.put(type, all);
                    }
                }, () -> {
                    heightless(x >> 4, z >> 4);
                }));
    }

    /** Horizon has no heights of a chunk: for the rest of this request. */
    void heightless(int x, int z) {
        HEIGHTLESS.computeIfAbsent(dimension(), d -> new it.unimi.dsi.fastutil.longs.LongOpenHashSet())
                .add(net.minecraft.world.level.ChunkPos.pack(x, z));
    }

    /** Chunks Horizon has no heights of (not loaded), so that they are asked for once a request, not per column. */
    private static final java.util.Map<Object, it.unimi.dsi.fastutil.longs.LongOpenHashSet> HEIGHTLESS = new java.util.concurrent.ConcurrentHashMap<>();

    /** Forgets every copied section: called as each request starts. */
    int blockEntityCount() {
        return blockEntities.size();
    }

    BridgeChunks bridgeChunks() {
        return chunks;
    }

    /** A block beside {@code pos} changed: what mods remember of the places around it is asked again. */
    void changedBeside(BlockPos pos) {
        if (blockEntities instanceof BlockEntities all) {
            all.around(pos);
        }
    }

    void forgetSections() {
        HEIGHTLESS.clear();
        alreadyState = null;
        chunks.forgetSections();
    }

    /** The chunk generator code placing features is handed. */
    net.minecraft.world.level.chunk.ChunkGenerator generator() {
        return chunks.getGenerator();
    }

    @Override
    public boolean removeBlock(BlockPos pos, boolean moved) {
        return setBlock(pos, getFluidState(pos).createLegacyBlock(), 3, 512);
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos pos) {
        BlockPos key = pos.immutable();
        BlockState state = getBlockState(key);
        BlockEntity entity = blockEntities.get(key);
        if (entity != null) {
            if (entity.getType().isValid(state)) {
                return entity;
            }
            // Horizon replaced the block without Copperbrew seeing it: what Minecraft does as the
            // block goes (a container drops what it holds), then the old data is gone.
            blockEntities.remove(key);
            blockEntityDimension.remove(key);
            try {
                entity.preRemoveSideEffects(key, entity.getBlockState());
            } catch (RuntimeException | LinkageError e) {
                System.err.println("Copperbrew: block entity at " + key.toShortString() + " not cleared up: " + e);
            }
            entity.setRemoved();
            entity = null;
        }
        Block block = state.getBlock();
        if (block == net.minecraft.world.level.block.Blocks.BEDROCK) {
            return Storages.at(this, bridge, key, state); // another engine's block, perhaps
        }
        if (block instanceof EntityBlock entityBlock) {
            net.minecraft.nbt.CompoundTag saved = savedBlockEntities.remove(key);
            if (saved != null) {
                entity = BlockEntity.loadStatic(key, state, saved, registryAccess());
                if (entity != null && !entity.getType().isValid(state)) {
                    entity = null;
                }
            }
            if (entity == null) {
                entity = made(entityBlock, key, state);
            }
            if (entity != null) {
                entity.setLevel(this);
                if (saved == null && isVanilla(entity)) {
                    loadHorizons(entity);
                }
                blockEntities.put(key, entity);
                blockEntityDimension.put(key, dimension().identifier().toString());
                touchedSet().add(key);
                try {
                    entity.clearRemoved(); // as a chunk does with each it is given
                } catch (RuntimeException | LinkageError e) {
                    System.err.println("Copperbrew: block entity at " + key.toShortString() + " not set up: " + e);
                }
            }
        }
        return entity;
    }

    /**
     * The block's block entity. Mods that give a block of theirs vanilla's (a sign's) or another mod's tell its type so
     * through their loader; where that was not heard, the type hears it here.
     */
    private BlockEntity made(EntityBlock block, BlockPos pos, BlockState state) {
        try {
            return block.newBlockEntity(pos, state);
        } catch (IllegalStateException refused) {
            var named = java.util.regex.Pattern.compile("^Invalid block entity (\\S+) ").matcher(String.valueOf(refused.getMessage()));
            var type = named.find() ? net.minecraft.core.registries.BuiltInRegistries.BLOCK_ENTITY_TYPE
                    .getValue(net.minecraft.resources.Identifier.parse(named.group(1))) : null;
            if (type == null || type.isValid(state)) {
                throw refused;
            }
            try {
                for (var field : net.minecraft.world.level.block.entity.BlockEntityType.class.getDeclaredFields()) {
                    if (field.getType() == java.util.Set.class && !java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                        field.setAccessible(true);
                        var blocks = new java.util.HashSet<Object>((java.util.Set<?>) field.get(type));
                        blocks.add(state.getBlock());
                        field.set(type, blocks);
                    }
                }
            } catch (ReflectiveOperationException e) {
                throw refused;
            }
            return block.newBlockEntity(pos, state);
        }
    }

    /** The loaders' {@code BlockEntity.onLoad}, and what a server does with a new one: once, before its first tick, when what is around it can be asked about. */
    private static final java.lang.reflect.Method ON_LOAD = java.util.Arrays.stream(BlockEntity.class.getMethods())
            .filter(m -> m.getName().equals("onLoad") && m.getParameterCount() == 0).findFirst().orElse(null);
    private static final java.util.Set<BlockEntity> TOLD_LOADED = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    private static void tellLoaded(BlockEntity entity) {
        if (!TOLD_LOADED.add(entity)) {
            return;
        }
        if (ON_LOAD != null) {
            try {
                ON_LOAD.invoke(entity);
            } catch (ReflectiveOperationException | LinkageError e) {
                Throwable cause = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
                System.err.println("Copperbrew: " + entity.getClass().getName() + ".onLoad failed: " + cause);
            }
        }
        try {
            entity.getUpdatePacket(); // a server sends it to the players near before the first tick, and mods make their storage then
        } catch (RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: " + entity.getClass().getName() + ".getUpdatePacket failed: " + e);
        }
    }

    private static boolean isVanilla(BlockEntity entity) {
        var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType());
        return type != null && "minecraft".equals(type.getNamespace());
    }

    /** What Horizon's block entities held as this request read them, to tell what the mods' code changed. */
    private Map<BlockPos, net.minecraft.nbt.CompoundTag> horizons;

    /** Gives a vanilla block's block entity what Horizon's holds (a chest's items, a sign's text). */
    private void loadHorizons(BlockEntity entity) {
        var data = bridge.askingIn(elsewhere, () -> bridge.blockEntityData(entity.getBlockPos()));
        if (data != null) {
            entity.loadWithComponents(net.minecraft.world.level.storage.TagValueInput.create(
                    net.minecraft.util.ProblemReporter.DISCARDING, registryAccess(), data));
            horizons.put(entity.getBlockPos(), entity.saveWithoutMetadata(registryAccess()));
        }
    }

    /** The mods' code puts its own block entity there (a carried chest set down with its items). */
    @Override
    public void setBlockEntity(BlockEntity entity) {
        BlockPos pos = entity.getBlockPos().immutable();
        entity.setLevel(this);
        entity.clearRemoved();
        BlockEntity old = blockEntities.put(pos, entity);
        if (old != null && old != entity) {
            old.setRemoved();
        }
        savedBlockEntities.remove(pos);
        horizons.remove(pos);
        blockEntityDimension.put(pos, dimension().identifier().toString());
        touchedSet().add(pos);
    }

    /** What it holds goes with it: nothing drops when the block is taken away after. */
    @Override
    public void removeBlockEntity(BlockPos pos) {
        BlockPos key = pos.immutable();
        BlockEntity entity = blockEntities.remove(key);
        blockEntityDimension.remove(key);
        savedBlockEntities.remove(key);
        horizons.remove(key);
        if (entity != null) {
            entity.setRemoved();
        }
        bridge.askingIn(elsewhere, () -> { bridge.removeBlockEntity(key); return null; });
    }

    /** The dimension each held block entity is in (the main world stands in for every dimension). */
    private Map<BlockPos, String> blockEntityDimension;

    private int adoptCountdown;

    /** Whether a block entity at {@code pos} is close enough to a player to load and tick. */
    private static boolean near(java.util.List<? extends net.minecraft.world.entity.player.Player> players, BlockPos pos) {
        return players.stream().anyMatch(p -> p.blockPosition().distManhattan(pos) < 160);
    }

    /** Where Horizon made a mod's block entity too far from any player to need it yet, by dimension. */
    private Map<String, java.util.Set<BlockPos>> farBlockEntities;

    /** Horizon made these with their blocks (a command, a chunk loading): so does Minecraft, once a player is near. */
    void madeBlockEntities(java.util.Collection<BlockPos> made, java.util.List<? extends net.minecraft.world.entity.player.Player> players) {
        for (BlockPos pos : made) {
            if (near(players, pos)) {
                try {
                    if (getBlockState(pos).hasBlockEntity()) {
                        getBlockEntity(pos);
                    }
                } catch (RuntimeException | LinkageError e) {
                    System.err.println("Copperbrew: block entity at " + pos.toShortString() + " not made: " + e);
                }
            } else {
                if (farBlockEntities == null) {
                    farBlockEntities = new HashMap<>();
                }
                farBlockEntities.computeIfAbsent(dimension().identifier().toString(), d -> new java.util.HashSet<>()).add(pos);
            }
        }
    }

    private static final java.util.Set<String> TICK_FAILURES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * One server tick of the block entities in the dimension the request is about, as Minecraft's
     * level ticks each loaded block entity through its block's ticker ({@code EntityBlock.getTicker}):
     * furnaces of mods, smelteries, machines. Saved ones near the players are loaded first (once a
     * second), as a chunk's block entities are when it loads. One whose block is gone (or whose chunk
     * is not loaded) goes back to the saved data, so nothing is lost and nothing ticks unseen.
     */
    com.google.gson.JsonArray tickBlockEntities(java.util.List<? extends net.minecraft.world.entity.player.Player> players) {
        com.google.gson.JsonArray drawn = new com.google.gson.JsonArray();
        String dim = dimension().identifier().toString();
        if (--adoptCountdown <= 0 && !players.isEmpty()) {
            adoptCountdown = 20;
            var far = farBlockEntities != null ? farBlockEntities.remove(dim) : null;
            if (far != null) {
                madeBlockEntities(far, players);
            }
            for (BlockPos pos : java.util.List.copyOf(savedBlockEntities.keySet())) {
                var tag = savedBlockEntities.get(pos);
                String saved = tag.getStringOr("copperbrew_dimension", dim);
                if (!saved.equals(dim) || !near(players, pos)) {
                    continue;
                }
                BlockState state = getBlockState(pos);
                var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getValue(net.minecraft.resources.Identifier.tryParse(tag.getStringOr("id", "")));
                if (type != null && type.isValid(state)) {
                    getBlockEntity(pos);
                }
            }
        }
        for (var entry : java.util.List.copyOf(blockEntities.entrySet())) {
            BlockPos pos = entry.getKey();
            BlockEntity entity = entry.getValue();
            // shortcut: only near a player, so a machine in a force-loaded chunk nobody is near waits;
            // tick those too once Horizon says which chunks tick.
            if (!dim.equals(blockEntityDimension.getOrDefault(pos, dim)) || !near(players, pos)) {
                continue;
            }
            BlockState state = getBlockState(pos);
            if (!entity.getType().isValid(state)) {
                blockEntities.remove(pos);
                blockEntityDimension.remove(pos);
                undraw(pos, drawn);
                if (!loadedAt(pos)) {
                    // Its chunk is not loaded (it reads as air): kept for when it loads.
                    try {
                        var tag = entity.saveWithFullMetadata(registryAccess());
                        tag.putString("copperbrew_dimension", dim);
                        savedBlockEntities.put(pos, tag);
                    } catch (RuntimeException e) {
                        // Not saved: nothing more to do.
                    }
                    continue;
                }
                // The block was broken or replaced: what Minecraft does as a block entity's block
                // goes (a container drops what it holds), then its data is gone.
                try {
                    entity.preRemoveSideEffects(pos, entity.getBlockState());
                } catch (RuntimeException | LinkageError e) {
                    System.err.println("Copperbrew: block entity at " + pos.toShortString() + " not cleared up: " + e);
                }
                entity.setRemoved();
                continue;
            }
            if (!(state.getBlock() instanceof EntityBlock block)) {
                continue;
            }
            if (entity.getBlockState() != state) {
                entity.setBlockState(state);
            }
            tellLoaded(entity);
            draw(pos, entity, players, drawn);
            try {
                @SuppressWarnings("unchecked")
                var ticker = (net.minecraft.world.level.block.entity.BlockEntityTicker<BlockEntity>)
                        block.getTicker(this, state, (net.minecraft.world.level.block.entity.BlockEntityType<BlockEntity>) entity.getType());
                if (ticker != null) {
                    ticker.tick(this, pos, state, entity);
                }
            } catch (RuntimeException | LinkageError e) {
                String key = entity.getType() + " " + e;
                if (TICK_FAILURES.add(key)) {
                    System.err.println("Copperbrew: block entity " + BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType())
                            + " at " + pos.toShortString() + " failed to tick: " + e);
                    for (var line : e.getStackTrace()) {
                        System.err.println("    at " + line);
                        if (line.getClassName().startsWith("dev.copperbrew")) {
                            break;
                        }
                    }
                }
            }
        }
        return drawn;
    }

    /** Whether Horizon gave the section holding {@code pos} (its chunk is loaded). */
    private boolean loadedAt(BlockPos pos) {
        if (isOutsideBuildHeight(pos.getY())) {
            return false;
        }
        var chunk = chunks.getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        return !Bridge.missing(chunk.getSection(getSectionIndex(pos.getY())));
    }

    /** What each block entity's renderer last drew (its ops, as sent), by position. */
    private Map<BlockPos, String> lastDrawn;

    /**
     * Records what the block entity's mod renderer draws now (every other tick, near a player)
     * and adds it to {@code drawn} when it changed: Horizon draws it every frame.
     */
    private void draw(BlockPos pos, BlockEntity entity, java.util.List<? extends net.minecraft.world.entity.player.Player> players,
            com.google.gson.JsonArray drawn) {
        if (Math.floorMod(getGameTime() + pos.hashCode(), 2) != 0 || players.stream().noneMatch(p -> p.blockPosition().distManhattan(pos) < 96)) {
            return;
        }
        if (lastDrawn == null) {
            lastDrawn = new HashMap<>();
        }
        com.google.gson.JsonArray ops = BridgeBlockRenders.draw(entity);
        if (ops == null) {
            return;
        }
        String text = Faces.pack(ops).toString();
        if (text.equals(lastDrawn.get(pos))) {
            return;
        }
        lastDrawn.put(pos.immutable(), text);
        com.google.gson.JsonObject one = new com.google.gson.JsonObject();
        com.google.gson.JsonArray at = new com.google.gson.JsonArray();
        at.add(pos.getX());
        at.add(pos.getY());
        at.add(pos.getZ());
        one.add("pos", at);
        one.add("ops", ops);
        drawn.add(one);
    }

    private void undraw(BlockPos pos, com.google.gson.JsonArray drawn) {
        if (lastDrawn != null && lastDrawn.remove(pos) != null) {
            com.google.gson.JsonObject one = new com.google.gson.JsonObject();
            com.google.gson.JsonArray at = new com.google.gson.JsonArray();
            at.add(pos.getX());
            at.add(pos.getY());
            at.add(pos.getZ());
            one.add("pos", at);
            one.add("ops", com.google.gson.JsonNull.INSTANCE);
            drawn.add(one);
        }
    }

    /** Block entities saved with the open world, not yet asked for again. */
    private Map<BlockPos, net.minecraft.nbt.CompoundTag> savedBlockEntities;

    /** Where the open world's block entities are kept ({@code <world>/copperbrew/block_entities.dat}). */
    private java.nio.file.Path blockEntityFile;

    /** The open world's folder for the mods' data ({@code <world>/copperbrew}), or null. */
    java.nio.file.Path dataFolder() {
        return blockEntityFile == null ? null : blockEntityFile.getParent();
    }

    /** A world opened: its saved block entities replace whatever was held. */
    void openWorld(java.nio.file.Path folder) throws java.io.IOException {
        blockEntities.clear();
        savedBlockEntities.clear();
        blockEntityFile = folder.resolve("block_entities.dat");
        if (java.nio.file.Files.exists(blockEntityFile)) {
            var root = net.minecraft.nbt.NbtIo.readCompressed(blockEntityFile, net.minecraft.nbt.NbtAccounter.unlimitedHeap());
            for (net.minecraft.nbt.Tag t : root.getListOrEmpty("block_entities")) {
                if (t instanceof net.minecraft.nbt.CompoundTag tag) {
                    savedBlockEntities.put(new BlockPos(tag.getIntOr("x", 0), tag.getIntOr("y", 0), tag.getIntOr("z", 0)), tag);
                }
            }
        }
    }

    /**
     * A helper's block entities (made by the world generation it ran), handed to the main process,
     * which keeps them: each its saved data, encoded. The helper forgets them.
     */
    com.google.gson.JsonArray takeBlockEntities() {
        com.google.gson.JsonArray all = new com.google.gson.JsonArray();
        for (BlockEntity entity : blockEntities.values()) {
            try {
                all.add(BridgeDimensions.encode(entity.saveWithFullMetadata(registryAccess())));
            } catch (RuntimeException e) {
                System.err.println("Copperbrew: a block entity made by world generation was not kept: " + e);
            }
        }
        blockEntities.clear();
        return all;
    }

    /** Block entities a helper made: kept as saved data, loaded when first asked for. */
    void adoptBlockEntities(com.google.gson.JsonArray all) {
        for (var e : all) {
            var tag = BridgeDimensions.decode(e.getAsString());
            BlockPos pos = new BlockPos(tag.getIntOr("x", 0), tag.getIntOr("y", 0), tag.getIntOr("z", 0));
            blockEntities.remove(pos);
            savedBlockEntities.put(pos, tag);
        }
    }

    /** Writes the block entities Copperbrew holds, and those not asked for since the world opened. */
    void saveBlockEntities() throws java.io.IOException {
        if (blockEntityFile == null) {
            return;
        }
        net.minecraft.nbt.ListTag list = new net.minecraft.nbt.ListTag();
        savedBlockEntities.values().forEach(list::add);
        for (var entry : blockEntities.entrySet()) {
            var tag = entry.getValue().saveWithFullMetadata(registryAccess());
            String dim = blockEntityDimension.get(entry.getKey());
            if (dim != null) {
                tag.putString("copperbrew_dimension", dim);
            }
            list.add(tag);
        }
        net.minecraft.nbt.CompoundTag root = new net.minecraft.nbt.CompoundTag();
        root.put("block_entities", list);
        java.nio.file.Files.createDirectories(blockEntityFile.getParent());
        net.minecraft.nbt.NbtIo.writeCompressed(root, blockEntityFile);
    }

    private int nextEntityId = 1_000_000_000;

    /** Ids of entities only Copperbrew knows, such as its stand-ins for Horizon's players. */
    @Override
    public int getNextEntityId() {
        return nextEntityId++;
    }

    @Override
    public boolean isClientSide() {
        return false;
    }

    @Override
    public MinecraftServer getServer() {
        return bridge == null ? super.getServer() : bridge.server(); // null while it is constructed
    }

    @Override
    public net.minecraft.world.level.storage.SavedDataStorage getDataStorage() {
        if (bridge == null) {
            return super.getDataStorage(); // while it is constructed
        }
        return bridge.server() instanceof BridgeServer server ? server.storageOf(dimension().identifier().toString())
                : bridge.server().getDataStorage();
    }

    @Override
    public ResourceKey<Level> dimension() {
        String id = elsewhere != null ? elsewhere : BridgeDimensions.requestedDimension();
        return id == null ? Level.OVERWORLD
                : ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION, net.minecraft.resources.Identifier.parse(id));
    }

    /**
     * The dimension this stand-in world is, when it is not the one each request is about: another
     * dimension's world, as a portal's far side or a mod's cross-dimension lookup sees it. Its
     * questions name its dimension; its biomes and generator are that dimension's.
     */
    private String elsewhere;

    /** The points of interest written in this dimension while the game runs (see {@link BridgePoi}). */
    @Override
    public net.minecraft.world.entity.ai.village.poi.PoiManager getPoiManager() {
        return BridgePoi.of(dimension().identifier().toString());
    }

    String elsewhere() {
        return elsewhere;
    }

    private net.minecraft.world.level.biome.BiomeManager biomes() {
        var biomes = elsewhere != null ? BridgeDimensions.biomesOf(elsewhere) : BridgeDimensions.currentBiomes();
        if (biomes == null && super.getBiomeManager() == null) {
            // A vanilla dimension: its biomes as Java's own source places them with the world's seed.
            String d = elsewhere != null ? elsewhere : BridgeDimensions.requestedDimension();
            biomes = BridgeDimensions.vanillaBiomes(d == null ? "minecraft:overworld" : d, seed);
        }
        return biomes;
    }


    private static final java.util.Map<String, BridgeLevel> OTHERS = new HashMap<>();

    /** Another dimension's stand-in world (made once, its copies of the world forgotten with each request's). */
    static synchronized BridgeLevel other(Bridge bridge, String dimension) {
        return OTHERS.computeIfAbsent(dimension, d -> {
            try {
                BridgeLevel made = create(bridge, BridgeServer.current());
                made.elsewhere = d;
                var type = typeFor(d);
                var field = Level.class.getDeclaredField("dimensionTypeRegistration");
                field.setAccessible(true);
                field.set(made, type);
                var key = Level.class.getDeclaredField("dimension");
                key.setAccessible(true);
                key.set(made, ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION, net.minecraft.resources.Identifier.parse(d)));
                return made;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("no stand-in world for " + d, e);
            }
        });
    }

    /** A dimension's type: a mod's own, or vanilla's. */
    private static net.minecraft.core.Holder<net.minecraft.world.level.dimension.DimensionType> typeFor(String d) {
        String key = d == null ? "" : d;
        Object[] last = lastType;
        if (last != null && key.equals(last[0])) {
            @SuppressWarnings("unchecked")
            var type = (net.minecraft.core.Holder<net.minecraft.world.level.dimension.DimensionType>) last[1];
            return type;
        }
        var known = TYPES.get(key);
        if (known == null) {
            known = findType(d);
            TYPES.put(key, known);
        }
        lastType = new Object[] {key, known};
        return known;
    }

    /** The dimension and type last asked for: nearly every ask is the same as the one before. */
    private static volatile Object[] lastType;

    /** Each dimension's type, by name (asked by every height check). */
    private static final java.util.Map<String, net.minecraft.core.Holder<net.minecraft.world.level.dimension.DimensionType>> TYPES =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static net.minecraft.core.Holder<net.minecraft.world.level.dimension.DimensionType> findType(String d) {
        var type = BridgeDimensions.typeOf(d);
        if (type != null) {
            return type;
        }
        var builtin = switch (d == null ? "" : d) {
            case "minecraft:the_nether" -> net.minecraft.world.level.dimension.BuiltinDimensionTypes.NETHER;
            case "minecraft:the_end" -> net.minecraft.world.level.dimension.BuiltinDimensionTypes.END;
            default -> net.minecraft.world.level.dimension.BuiltinDimensionTypes.OVERWORLD;
        };
        return HorizonExport.registries().lookupOrThrow(net.minecraft.core.registries.Registries.DIMENSION_TYPE).getOrThrow(builtin);
    }

    /**
     * The type of the dimension this world is now (the request's, for the main one): its height,
     * light and coordinate scale, which portals and features read.
     */
    @Override
    public net.minecraft.core.Holder<net.minecraft.world.level.dimension.DimensionType> dimensionTypeRegistration() {
        if (elsewhere == null && BridgeDimensions.requestedDimension() != null) {
            return typeFor(BridgeDimensions.requestedDimension());
        }
        return super.dimensionTypeRegistration();
    }

    @Override
    public net.minecraft.world.level.dimension.DimensionType dimensionType() {
        return dimensionTypeRegistration().value();
    }

    /**
     * The dimension's environment (fast lava, water evaporating, sky light...), as vanilla's level
     * builds it in its constructor, which the bridge's world skips: one per dimension type.
     */
    @Override
    public net.minecraft.world.attribute.EnvironmentAttributeSystem environmentAttributes() {
        return ATTRIBUTES.computeIfAbsent(dimensionTypeRegistration(), t -> {
            try {
                return net.minecraft.world.attribute.EnvironmentAttributeSystem.builder().addDefaultLayers(this).build();
            } catch (RuntimeException | LinkageError e) {
                return net.minecraft.world.attribute.EnvironmentAttributeSystem.builder().build();
            }
        });
    }

    /** By dimension type (the bridge's worlds are allocated: no instance field is initialised). */
    private static final java.util.Map<Object, net.minecraft.world.attribute.EnvironmentAttributeSystem> ATTRIBUTES =
            new java.util.concurrent.ConcurrentHashMap<>();

    static synchronized void forgetOthers() {
        for (BridgeLevel other : OTHERS.values()) {
            other.forgetSections();
        }
    }

    @Override
    public RandomSource getRandom() {
        return random;
    }

    @Override
    public RegistryAccess registryAccess() {
        return HorizonExport.registries();
    }

    @Override
    public net.minecraft.server.level.ServerChunkCache getChunkSource() {
        return chunks == null ? super.getChunkSource() : chunks;
    }

    /** A mod changed a block entity and wants players to see it. */
    void blockEntitySynced(BlockPos pos) {
        bridge.note("block entity changed at " + pos.toShortString());
    }

    /** Horizon asks only about loaded positions. */
    @Override
    public boolean hasChunk(int chunkX, int chunkZ) {
        return true;
    }

    // Updates Horizon makes itself when a block changes there.
    @Override
    public void updateNeighbourForOutputSignal(BlockPos pos, Block block) {
    }

    @Override
    public void sendBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags) {
        // Horizon makes the block's own update; the mods' client side hears of its block entity.
        BridgeClient.StandInLevel.blockUpdated(this, pos);
    }

    @Override
    public void updateNeighborsAt(BlockPos pos, Block block, Orientation orientation) {
    }

    @Override
    public void playSound(net.minecraft.world.entity.Entity except, BlockPos pos, net.minecraft.sounds.SoundEvent sound,
            net.minecraft.sounds.SoundSource source, float volume, float pitch) {
        bridge.askingIn(elsewhere, () -> { bridge.sound(sound, source, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, volume, pitch); return null; });
    }

    @Override
    public void playSound(net.minecraft.world.entity.Entity except, double x, double y, double z,
            net.minecraft.sounds.SoundEvent sound, net.minecraft.sounds.SoundSource source, float volume, float pitch) {
        bridge.askingIn(elsewhere, () -> { bridge.sound(sound, source, x, y, z, volume, pitch); return null; });
    }

    @Override
    public void playSound(net.minecraft.world.entity.Entity except, double x, double y, double z,
            net.minecraft.core.Holder<net.minecraft.sounds.SoundEvent> sound, net.minecraft.sounds.SoundSource source,
            float volume, float pitch) {
        bridge.askingIn(elsewhere, () -> { bridge.sound(sound.value(), source, x, y, z, volume, pitch); return null; });
    }

    @Override
    public void addParticle(net.minecraft.core.particles.ParticleOptions particle, double x, double y, double z,
            double dx, double dy, double dz) {
    }

    /**
     * The level's entities, as mods' searches see them: the twins of the mods' creatures and the
     * players of the dimension whose creatures tick. Horizon's own entities are not here.
     */
    @Override
    public net.minecraft.world.entity.Entity getEntity(java.util.UUID uuid) {
        return BridgeCreatures.byUuid(uuid);
    }

    @Override
    public net.minecraft.world.entity.Entity getEntity(int id) {
        return BridgeCreatures.byId(id);
    }

    @Override
    public net.minecraft.world.entity.player.Player getPlayerByUUID(java.util.UUID uuid) {
        return BridgeCreatures.byUuid(uuid) instanceof net.minecraft.world.entity.player.Player p ? p : null;
    }

    @Override
    public net.minecraft.world.level.entity.LevelEntityGetter<net.minecraft.world.entity.Entity> getEntities() {
        if (entityGetter == null || entityGetterOf != bridge.requests()) {
            entityGetterOf = bridge.requests();
            entityGetter = sectioned();
        }
        return entityGetter;
    }

    private net.minecraft.world.level.entity.LevelEntityGetter<net.minecraft.world.entity.Entity> entityGetter;
    private int entityGetterOf;

    /**
     * Minecraft's own kind, as mods look inside it: its sections hold the entities there were when
     * a request first asked (shortcut: not those added since, fill them as they are born once a mod needs that).
     */
    private static net.minecraft.world.level.entity.LevelEntityGetter<net.minecraft.world.entity.Entity> sectioned() {
        var sections = new net.minecraft.world.level.entity.EntitySectionStorage<net.minecraft.world.entity.Entity>(
                net.minecraft.world.entity.Entity.class, chunk -> net.minecraft.world.level.entity.Visibility.TICKING);
        for (var e : BridgeCreatures.all()) {
            sections.getOrCreateSection(net.minecraft.core.SectionPos.asLong(e.blockPosition())).add(e);
        }
        return new net.minecraft.world.level.entity.LevelEntityGetterAdapter<>(new net.minecraft.world.level.entity.EntityLookup<>(), sections) {
            @Override
            public net.minecraft.world.entity.Entity get(int id) {
                return BridgeCreatures.byId(id);
            }

            @Override
            public net.minecraft.world.entity.Entity get(java.util.UUID uuid) {
                return BridgeCreatures.byUuid(uuid);
            }

            @Override
            public Iterable<net.minecraft.world.entity.Entity> getAll() {
                return BridgeCreatures.all();
            }

            @Override
            public <U extends net.minecraft.world.entity.Entity> void get(
                    net.minecraft.world.level.entity.EntityTypeTest<net.minecraft.world.entity.Entity, U> test,
                    net.minecraft.util.AbortableIterationConsumer<U> consumer) {
                for (var e : BridgeCreatures.all()) {
                    U u = test.tryCast(e);
                    if (u != null && consumer.accept(u).shouldAbort()) {
                        return;
                    }
                }
            }

            @Override
            public void get(net.minecraft.world.phys.AABB box, java.util.function.Consumer<net.minecraft.world.entity.Entity> consumer) {
                BridgeCreatures.forEachIn(box, consumer);
            }

            @Override
            public <U extends net.minecraft.world.entity.Entity> void get(
                    net.minecraft.world.level.entity.EntityTypeTest<net.minecraft.world.entity.Entity, U> test,
                    net.minecraft.world.phys.AABB box, net.minecraft.util.AbortableIterationConsumer<U> consumer) {
                for (var e : BridgeCreatures.all()) {
                    U u = test.tryCast(e);
                    if (u != null && e.getBoundingBox().intersects(box) && consumer.accept(u).shouldAbort()) {
                        return;
                    }
                }
            }
        };
    }

    /** A block's later update (leaves settling, a sapling's check): Horizon keeps the schedule. */
    @Override
    public void scheduleTick(BlockPos pos, net.minecraft.world.level.block.Block block, int delay,
            net.minecraft.world.ticks.TickPriority priority) {
        bridge.askingIn(elsewhere, () -> {
            bridge.scheduleTick(pos, "block", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block).toString(), delay);
            return null;
        });
    }

    @Override
    public void scheduleTick(BlockPos pos, net.minecraft.world.level.block.Block block, int delay) {
        scheduleTick(pos, block, delay, net.minecraft.world.ticks.TickPriority.NORMAL);
    }

    @Override
    public void scheduleTick(BlockPos pos, net.minecraft.world.level.material.Fluid fluid, int delay,
            net.minecraft.world.ticks.TickPriority priority) {
        bridge.askingIn(elsewhere, () -> {
            bridge.scheduleTick(pos, "fluid", net.minecraft.core.registries.BuiltInRegistries.FLUID.getKey(fluid).toString(), delay);
            return null;
        });
    }

    @Override
    public void scheduleTick(BlockPos pos, net.minecraft.world.level.material.Fluid fluid, int delay) {
        scheduleTick(pos, fluid, delay, net.minecraft.world.ticks.TickPriority.NORMAL);
    }
}
