package dev.copperbrew.fabric.game;

import java.util.List;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;

/**
 * The bridge level's chunk map: which players watch an entity or a chunk, which mods ask before
 * sending them something.
 */
public class BridgeChunkMap extends ChunkMap {
    @SuppressWarnings("unused")
    private BridgeChunkMap() {
        super(null, null, null, null, null, null, null, null, null, null, 0, false);
        throw new AssertionError("allocated, never constructed");
    }

    static BridgeChunkMap create() throws ReflectiveOperationException {
        return Allocate.instance(BridgeChunkMap.class);
    }

    /** The players near enough to be sent what happens at a place; Horizon knows who really sees it. */
    private List<ServerPlayer> near(double x, double z) {
        return bridgeLevel.players().stream().filter(p -> Math.abs(p.getX() - x) < 160 && Math.abs(p.getZ() - z) < 160).toList();
    }

    @Override
    public List<ServerPlayer> getPlayers(ChunkPos pos, boolean edgeOnly) {
        return near(pos.getMinBlockX() + 8, pos.getMinBlockZ() + 8);
    }

    /** An entity as the chunk map tracks it, made when asked for: mods send its watchers their packets through it. */
    private Object tracked(int id) {
        Entity entity = bridgeLevel.getEntity(id);
        if (entity == null) {
            return null;
        }
        try {
            Class<?> type = Class.forName("net.minecraft.server.level.ChunkMap$TrackedEntity");
            Object tracked = Allocate.instance(type);
            BridgeClient.set(type, tracked, "entity", entity);
            var watching = new java.util.HashSet<>();
            near(entity.getX(), entity.getZ()).stream().filter(p -> p != entity).forEach(p -> watching.add(p.connection));
            BridgeClient.set(type, tracked, "seenBy", watching);
            return tracked;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private BridgeChunks chunks;

    static BridgeChunkMap create(BridgeChunks chunks, BridgeLevel level) throws ReflectiveOperationException {
        BridgeChunkMap map = create();
        BridgeClient.set(ChunkMap.class, map, "entityMap", new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<Object>() {
            @Override
            public Object get(int id) {
                return map.tracked(id);
            }
        });
        BridgeClient.set(ChunkMap.class, map, "visibleChunkMap", new it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<>());
        BridgeClient.set(ChunkMap.class, map, "level", level);
        map.chunks = chunks;
        map.bridgeLevel = level;
        Allocate.fill(map, null);
        return map;
    }

    private Tickets tickets;

    @Override
    public net.minecraft.server.level.DistanceManager getDistanceManager() {
        if (tickets == null) {
            try {
                tickets = Allocate.instance(Tickets.class);
                Allocate.fill(tickets, null);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            tickets.map = this;
        }
        return tickets;
    }

    /** Which chunks tick: those Horizon holds. No {@code @Override}s: each version of Minecraft has only some of these. */
    static class Tickets extends net.minecraft.server.level.DistanceManager {
        BridgeChunkMap map;

        @SuppressWarnings("unused")
        private Tickets() {
            super(null, null, null);
            throw new AssertionError("allocated, never constructed");
        }

        public boolean inEntityTickingRange(long chunk) {
            return map.bridgeLevel.getChunkSource().hasChunk((int) chunk, (int) (chunk >> 32));
        }

        public boolean inBlockTickingRange(long chunk) {
            return inEntityTickingRange(chunk);
        }

        protected boolean isChunkToRemove(long chunk) {
            return false;
        }

        protected ChunkHolder getChunk(long chunk) {
            return map.getVisibleChunkIfPresent(chunk);
        }

        protected ChunkHolder updateChunkScheduling(long chunk, int level, ChunkHolder holder, int was) {
            return holder;
        }
    }

    private BridgeLevel bridgeLevel;

    /** Every chunk is there and ticking, as Horizon holds them: mods' pathfinders ask here before they read a chunk. */
    @Override
    public ChunkHolder getVisibleChunkIfPresent(long at) {
        ChunkHolder holder = new ChunkHolder(new ChunkPos((int) at, (int) (at >> 32)), 31, bridgeLevel, null, null, null) {
            @Override
            public boolean blockChanged(net.minecraft.core.BlockPos pos) {
                bridgeLevel.getChunkSource().blockChanged(pos);
                return true;
            }
        };
        var loaded = java.util.concurrent.CompletableFuture.completedFuture(ChunkResult.of(chunks.getChunkNow((int) at, (int) (at >> 32))));
        try {
            for (String field : new String[] {"fullChunkFuture", "tickingChunkFuture", "entityTickingChunkFuture"}) {
                BridgeClient.set(ChunkHolder.class, holder, field, loaded);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return holder;
    }

    @Override
    protected net.minecraft.world.level.levelgen.RandomState randomState() {
        return BridgeDimensions.randomOf(bridgeLevel.dimension().identifier().toString());
    }

    /** The generator the level's chunk source answers (a mod dimension's own, or the overworld's). */
    @Override
    protected net.minecraft.world.level.chunk.ChunkGenerator generator() {
        var current = BridgeDimensions.currentGenerator();
        return current != null ? current : chunks.getGenerator();
    }
}
