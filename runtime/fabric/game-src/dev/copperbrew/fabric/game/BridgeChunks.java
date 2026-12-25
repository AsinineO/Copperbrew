package dev.copperbrew.fabric.game;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.Level;

/**
 * The chunk source of a {@link BridgeLevel}. Horizon holds the chunks; mods reach this to tell
 * players about a change ({@code blockChanged}, which Balm's block-entity sync calls), which the
 * bridge passes on.
 */
public class BridgeChunks extends ServerChunkCache {
    private BridgeLevel level;

    @SuppressWarnings("unused")
    private BridgeChunks() {
        super(null, null, null, null, null, null, 0, 0, false, null);
        throw new AssertionError("allocated, never constructed");
    }

    static BridgeChunks create(BridgeLevel level) throws ReflectiveOperationException {
        BridgeChunks chunks = Allocate.instance(BridgeChunks.class);
        // The parts of the one Minecraft made with the level, if it was constructed.
        var source = net.minecraft.server.level.ServerLevel.class.getDeclaredField("chunkSource");
        source.setAccessible(true);
        Object real = source.get(level);
        for (var field : ServerChunkCache.class.getDeclaredFields()) {
            if (real != null && !java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                field.setAccessible(true);
                field.set(chunks, field.get(real));
            }
        }
        var map = ServerChunkCache.class.getDeclaredField("chunkMap");
        map.setAccessible(true);
        map.set(chunks, BridgeChunkMap.create(chunks));
        chunks.level = level;
        return chunks;
    }

    @Override
    public boolean hasChunk(int x, int z) {
        return true;
    }

    @Override
    public net.minecraft.world.level.storage.SavedDataStorage getDataStorage() {
        return level.getDataStorage();
    }

    @Override
    public boolean hasEntityWithId(int id) {
        return false;
    }

    @Override
    public Level getLevel() {
        return level;
    }

    @Override
    public void blockChanged(BlockPos pos) {
        level.blockEntitySynced(pos);
    }

    /** Chunk tickets: Horizon loads chunks itself, so a mod's request is ready at once. */
    @Override
    public java.util.concurrent.CompletableFuture<?> addTicketAndLoadWithRadius(net.minecraft.server.level.TicketType type,
            net.minecraft.world.level.ChunkPos pos, int radius) {
        return java.util.concurrent.CompletableFuture.completedFuture(null);
    }

    @Override
    public void addTicketWithRadius(net.minecraft.server.level.TicketType type, net.minecraft.world.level.ChunkPos pos, int radius) {
    }

    @Override
    public void removeTicketWithRadius(net.minecraft.server.level.TicketType type, net.minecraft.world.level.ChunkPos pos, int radius) {
    }

    @Override
    public void addTicket(net.minecraft.server.level.Ticket ticket, net.minecraft.world.level.ChunkPos pos) {
    }

    /**
     * The world generator, as features placed after the world was made (a tree from a sapling)
     * are handed it: Horizon generates the world, so this one is never asked to make terrain. One
     * with the dimension's settings (its sea level) and each biome's own features to read.
     */
    @Override
    public net.minecraft.world.level.chunk.ChunkGenerator getGenerator() {
        // In a mod dimension, its own generator (its sea level, its biome source).
        var current = level.elsewhere() != null ? BridgeDimensions.generatorOf(level.elsewhere())
                : BridgeDimensions.currentGenerator();
        if (current != null) {
            return current;
        }
        return GENERATORS.computeIfAbsent(level.dimension().identifier().getPath(), dimension -> {
            var registries = level.registryAccess();
            var settings = switch (dimension) {
                case "the_nether" -> net.minecraft.world.level.levelgen.NoiseGeneratorSettings.NETHER;
                case "the_end" -> net.minecraft.world.level.levelgen.NoiseGeneratorSettings.END;
                default -> net.minecraft.world.level.levelgen.NoiseGeneratorSettings.OVERWORLD;
            };
            return new net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator(
                    new net.minecraft.world.level.biome.FixedBiomeSource(registries.lookupOrThrow(net.minecraft.core.registries.Registries.BIOME)
                            .getOrThrow(net.minecraft.world.level.biome.Biomes.PLAINS)),
                    registries.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE_SETTINGS).getOrThrow(settings));
        });
    }

    private static final java.util.Map<String, net.minecraft.world.level.chunk.ChunkGenerator> GENERATORS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** A chunk for code that reads whole sections; see {@link BridgeChunk}. */
    @Override
    public net.minecraft.world.level.chunk.ChunkAccess getChunk(int x, int z, net.minecraft.world.level.chunk.status.ChunkStatus status, boolean load) {
        return getChunkNow(x, z);
    }

    @Override
    public net.minecraft.world.level.chunk.LevelChunk getChunkNow(int x, int z) {
        return chunks().computeIfAbsent(net.minecraft.world.level.ChunkPos.pack(x, z), key -> {
            try {
                return BridgeChunk.create(level, x, z);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("no stand-in chunk", e);
            }
        });
    }

    /** A block written through the bridge: copied sections holding it follow. */
    void written(net.minecraft.core.BlockPos pos, net.minecraft.world.level.block.state.BlockState state) {
        if (copies == null) {
            return;
        }
        BridgeChunk chunk = copies.get(net.minecraft.world.level.ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4));
        if (chunk != null) {
            chunk.written(pos, state);
        }
    }

    /** Copies kept between creature ticks, per dimension. */
    private java.util.Map<String, java.util.Map<Long, BridgeChunk>> kept;

    /**
     * A creature tick in {@code dimension}: its copies are kept from the last one but for the
     * sections Horizon changed ({@code changed}, {@code [x, y, z]}) and the chunks it unloaded.
     */
    void keep(String dimension, com.google.gson.JsonArray changed, com.google.gson.JsonArray unloaded) {
        if (kept == null) {
            kept = new java.util.HashMap<>();
        }
        java.util.Map<Long, BridgeChunk> chunks = kept.computeIfAbsent(dimension, d -> new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>());
        // Only a bound should an unload go unheard: well past the largest view distance's chunks, or
        // every tick would copy them all afresh.
        if (chunks.size() > 32768) {
            chunks.clear();
        }
        if (changed != null) {
            for (var c : changed) {
                var at = c.getAsJsonArray();
                BridgeChunk chunk = chunks.get(net.minecraft.world.level.ChunkPos.pack(at.get(0).getAsInt(), at.get(2).getAsInt()));
                if (chunk != null) {
                    chunk.forgetSection(at.get(1).getAsInt());
                }
            }
        }
        if (unloaded != null) {
            for (var c : unloaded) {
                var at = c.getAsJsonArray();
                chunks.remove(net.minecraft.world.level.ChunkPos.pack(at.get(0).getAsInt(), at.get(1).getAsInt()));
            }
        }
        copies = chunks;
        keeping = true;
    }

    @Override
    public String toString() {
        return (copies == null ? 0 : copies.size()) + " chunks copied, " + level.blockEntityCount() + " block entities";
    }

    /** Whether {@link #copies} are a creature tick's, kept for the next. */
    private boolean keeping;

    /** The creature tick is over: the next request copies afresh, keeping the kept copies apart. */
    void release() {
        copies = null;
        keeping = false;
    }

    /**
     * Copied sections are stale once Horizon has run (each request starts afresh); but not a
     * creature tick's, when the request came inside it: Horizon says which of those it changed.
     */
    void forgetSections() {
        if (keeping) {
            return;
        }
        chunks().clear();
    }

    private java.util.Map<Long, BridgeChunk> chunks() {
        // Allocated without its constructor: the map is made on first use.
        if (copies == null) {
            // Keyed by the packed position with a mixing hash: a boxed Long's (x ^ z) collides on diagonals.
            copies = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        }
        return copies;
    }

    private java.util.Map<Long, BridgeChunk> copies;

    /**
     * What a vanilla server sends the players watching an entity (its new equipment, an animation):
     * Horizon's body shows the entity to them, so nothing is sent from here.
     */
    @Override
    public void sendToTrackingPlayers(net.minecraft.world.entity.Entity entity,
            net.minecraft.network.protocol.Packet<? super net.minecraft.network.protocol.game.ClientGamePacketListener> packet) {
    }

    @Override
    public void sendToTrackingPlayersAndSelf(net.minecraft.world.entity.Entity entity,
            net.minecraft.network.protocol.Packet<? super net.minecraft.network.protocol.game.ClientGamePacketListener> packet) {
    }

    @Override
    public void sendToTrackingPlayersFiltered(net.minecraft.world.entity.Entity entity,
            net.minecraft.network.protocol.Packet<? super net.minecraft.network.protocol.game.ClientGamePacketListener> packet,
            java.util.function.Predicate<net.minecraft.server.level.ServerPlayer> filter) {
    }
}
