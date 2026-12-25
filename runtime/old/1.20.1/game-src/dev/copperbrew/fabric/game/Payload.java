package dev.copperbrew.fabric.game;

import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket;
import net.minecraft.resources.ResourceLocation;

/** What a mod sends to the other side here: the name of its channel, and bytes. */
public record Payload(ResourceLocation id, FriendlyByteBuf data) {
    static Payload of(ClientboundCustomPayloadPacket packet) {
        return new Payload(packet.getIdentifier(), packet.getData());
    }

    static Payload of(ServerboundCustomPayloadPacket packet) {
        return new Payload(packet.getIdentifier(), packet.getData());
    }

    /** Itself: later versions keep the name in the payload's type. */
    public Payload type() {
        return this;
    }

    public ClientboundCustomPayloadPacket toClient() {
        return new ClientboundCustomPayloadPacket(id, data);
    }

    public ServerboundCustomPayloadPacket toServer() {
        return new ServerboundCustomPayloadPacket(id, data);
    }

    /** One end of the line between a player's two sides, which mods send on directly. */
    static final class Wire extends Connection {
        private final PacketListener end;

        Wire(PacketFlow flow, PacketListener end) {
            super(flow);
            this.end = end;
            try { // Netty's embedded channel, nothing sent anywhere: loaders keep a connection's state on it
                var channel = Names.declaredField(Connection.class, "channel");
                channel.setAccessible(true);
                channel.set(this, new io.netty.channel.embedded.EmbeddedChannel());
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public PacketListener getPacketListener() {
            return end;
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public void send(Packet<?> packet, net.minecraft.network.PacketSendListener listener) {
            if (end instanceof BridgeConnection server) {
                server.send(packet);
            } else {
                ((net.minecraft.client.multiplayer.ClientPacketListener) end).send(packet);
            }
        }
    }
}
