package dev.copperbrew.fabric.game;

import java.lang.reflect.Field;
import java.util.HashSet;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

/**
 * The game connection of a {@link BridgePlayer}. Packets the mods' server code sends a player are
 * meant for the mods' client code, which Copperbrew does not run yet; they are recorded, not sent.
 * Fabric's networking state for the connection (the field its mixin adds) says the player accepts
 * no mod channels, so Fabric and Balm skip mod packets instead of failing.
 *
 * <p>Allocated without a constructor, like {@link BridgeLevel}.
 */
public class BridgeConnection extends ServerGamePacketListenerImpl {
    private Bridge bridge;
    private BridgePlayer player;

    @SuppressWarnings("unused")
    private BridgeConnection() {
        super(null, null, null, null);
        throw new AssertionError("allocated, never constructed");
    }

    static BridgeConnection create(Bridge bridge, BridgePlayer player) throws ReflectiveOperationException {
        BridgeConnection connection = Allocate.instance(BridgeConnection.class);
        connection.bridge = bridge;
        connection.player = player;
        setFabricAddon(connection);
        return connection;
    }

    /** Fills the field Fabric's networking mixin adds, if Fabric API is present, with no channels. */
    private static void setFabricAddon(BridgeConnection connection) throws ReflectiveOperationException {
        Class<?> addonType;
        try {
            addonType = Class.forName("net.fabricmc.fabric.impl.networking.server.ServerPlayNetworkAddon", false,
                    BridgeConnection.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            return;
        }
        Object addon = Allocate.instance(addonType);
        for (Class<?> c = addonType; c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getName().equals("sendableChannels")) {
                    f.setAccessible(true);
                    f.set(addon, new HashSet<>());
                }
            }
        }
        for (Field f : ServerGamePacketListenerImpl.class.getDeclaredFields()) {
            if (f.getType() == addonType) {
                f.setAccessible(true);
                f.set(connection, addon);
            }
        }
    }

    @Override
    public void send(Packet<?> packet) {
        bridge.note("packet to " + player.getGameProfile().name() + ": " + packet.type());
    }

    @Override
    public void send(Packet<?> packet, io.netty.channel.ChannelFutureListener listener) {
        send(packet);
    }
}
