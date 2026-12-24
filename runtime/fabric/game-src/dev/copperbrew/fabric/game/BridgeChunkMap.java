package dev.copperbrew.fabric.game;

import java.util.List;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;

/**
 * The bridge level's chunk map: which players watch an entity or a chunk, which mods ask before
 * sending them something. Horizon's players watch Horizon's bodies, so none watch from here: what
 * the mods send them that way is not sent.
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

    // NeoForge's (not in vanilla's ChunkMap).
    public List<ServerPlayer> getPlayersWatching(Entity entity) {
        return List.of();
    }

    @Override
    public List<ServerPlayer> getPlayers(ChunkPos pos, boolean edgeOnly) {
        return List.of();
    }

    private BridgeChunks chunks;

    static BridgeChunkMap create(BridgeChunks chunks) throws ReflectiveOperationException {
        BridgeChunkMap map = create();
        // Who sees which entity: Horizon sends those to the clients itself, so none here.
        BridgeClient.set(ChunkMap.class, map, "entityMap", new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>());
        map.chunks = chunks;
        return map;
    }

    /** The generator the level's chunk source answers (a mod dimension's own, or the overworld's). */
    @Override
    protected net.minecraft.world.level.chunk.ChunkGenerator generator() {
        var current = BridgeDimensions.currentGenerator();
        return current != null ? current : chunks.getGenerator();
    }
}
