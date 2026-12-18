package dev.copperbrew.fabric.game;

import java.util.Map;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** The bridge's networking under Fabric: Fabric API's receivers, with Fabric's contexts and senders. */
final class FabricBridgeNetworking implements BridgeNetworking {
    @Override
    public boolean receiveOnClient(CustomPacketPayload payload, BridgeClient client) {
        // Fabric's ClientPlayNetworking.Context: the client, its player, and a sender back to the server.
        return FabricNetworking.CLIENT.receive(payload, FabricNetworking.CLIENT.context(
                Map.of("client", client.minecraft(), "player", client.clientPlayer(), "responseSender", sender(client, true))));
    }

    @Override
    public boolean receiveOnServer(CustomPacketPayload payload, BridgeClient client) {
        // Fabric's ServerPlayNetworking.Context: the server, the player, and a sender back to the client.
        return FabricNetworking.SERVER.receive(payload, FabricNetworking.SERVER.context(
                Map.of("server", client.bridge().server(), "player", client.serverSidePlayer(), "responseSender", sender(client, false))));
    }

    /** Fabric's {@code PacketSender}, for replies. */
    private static Object sender(BridgeClient client, boolean fromClient) {
        return FabricNetworking.sender(
                payload -> fromClient ? new net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket(payload)
                        : new net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket(payload),
                packet -> {
                    if (packet instanceof net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket p) {
                        client.send(p.payload(), true);
                    } else if (packet instanceof net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket p) {
                        client.send(p.payload(), false);
                    }
                });
    }
}
