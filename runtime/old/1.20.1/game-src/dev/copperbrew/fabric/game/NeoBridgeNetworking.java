package dev.copperbrew.fabric.game;

import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraftforge.network.NetworkHooks;

/** The bridge's networking under Forge: its channels, handed what the other side sent. */
final class NeoBridgeNetworking implements BridgeNetworking {
    @Override
    public boolean receiveOnClient(Payload payload, BridgeClient client) {
        return NetworkHooks.onCustomPayload(payload.toClient(), ((ClientPacketListener) client.listener()).getConnection());
    }

    @Override
    public boolean receiveOnServer(Payload payload, BridgeClient client) {
        return NetworkHooks.onCustomPayload(payload.toServer(), client.serverSidePlayer().connection.connection);
    }
}
