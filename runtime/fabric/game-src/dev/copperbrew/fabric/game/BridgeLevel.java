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
    private RandomSource random;
    private BridgeChunks chunks;
    private net.minecraft.world.level.storage.PrimaryLevelData data;

    /** A server tick of the mods' creatures: the world's clock moves on. */
    void ticked() {
        data.setGameTime(data.getGameTime() + 1);
    }

    @SuppressWarnings("unused")
    private BridgeLevel() {
        super(null, null, null, null, null, null, false, 0L, null, false);
        throw new AssertionError("allocated by BridgeLevel.create, never constructed");
    }

    static BridgeLevel create(Bridge bridge) throws ReflectiveOperationException {
        BridgeLevel level = Allocate.instance(BridgeLevel.class);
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
        level.blockEntities = new HashMap<>();
        level.savedBlockEntities = new HashMap<>();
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
        // The world's data (its time, difficulty, weather), which mobs' goals read, and the map of
        // multi-part mobs' parts: the level was never constructed, so both are made here.
        var settings = new net.minecraft.world.level.LevelSettings("copperbrew", net.minecraft.world.level.GameType.SURVIVAL,
                net.minecraft.world.level.LevelSettings.DifficultySettings.DEFAULT, true,
                net.minecraft.world.level.WorldDataConfiguration.DEFAULT);
        level.data = new net.minecraft.world.level.storage.PrimaryLevelData(settings,
                net.minecraft.world.level.storage.PrimaryLevelData.SpecialWorldProperty.NONE,
                com.mojang.serialization.Lifecycle.stable());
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
        return level;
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
        net.minecraft.world.level.chunk.LevelChunk chunk = chunks.getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        return chunk.getSection(getSectionIndex(pos.getY())).getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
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
                bridge.sendBlockData(pos, entity.getBlockState().getBlock(), entity.saveWithoutMetadata(registryAccess()));
                blockEntities.remove(pos);
            }
        }
        touched.clear();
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
        return bridge.askingIn(elsewhere, () -> bridge.height(type, x, z, getMinY()));
    }

    /** Forgets every copied section: called as each request starts. */
    BridgeChunks bridgeChunks() {
        return chunks;
    }

    void forgetSections() {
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
            // Horizon replaced the block without Copperbrew seeing it: the old data is gone.
            blockEntities.remove(key);
            entity = null;
        }
        Block block = state.getBlock();
        if (block instanceof EntityBlock entityBlock) {
            net.minecraft.nbt.CompoundTag saved = savedBlockEntities.remove(key);
            if (saved != null) {
                entity = BlockEntity.loadStatic(key, state, saved, registryAccess());
                if (entity != null && !entity.getType().isValid(state)) {
                    entity = null;
                }
            }
            if (entity == null) {
                entity = entityBlock.newBlockEntity(key, state);
            }
            if (entity != null) {
                entity.setLevel(this);
                blockEntities.put(key, entity);
                touchedSet().add(key);
            }
        }
        return entity;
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
        for (BlockEntity entity : blockEntities.values()) {
            list.add(entity.saveWithFullMetadata(registryAccess()));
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
        return bridge.server();
    }

    @Override
    public net.minecraft.world.level.storage.SavedDataStorage getDataStorage() {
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
                BridgeLevel made = create(bridge);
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
        return chunks;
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
        return new net.minecraft.world.level.entity.LevelEntityGetter<>() {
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
