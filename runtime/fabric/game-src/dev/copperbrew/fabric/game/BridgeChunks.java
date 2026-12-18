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
        chunks.level = level;
        return chunks;
    }

    @Override
    public boolean hasChunk(int x, int z) {
        return true;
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
}
