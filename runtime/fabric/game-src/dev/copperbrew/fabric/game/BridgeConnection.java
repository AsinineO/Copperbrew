package dev.copperbrew.fabric.game;

import java.lang.reflect.Field;
import java.util.HashSet;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

/**
 * The game connection of a {@link BridgePlayer}. Packets the mods' server code sends a player are
 * meant for the mods' client code, which Copperbrew does not run yet; they are recorded, not sent.
 * Packets to the local player go to the mods' client-side code ({@link BridgeClient}), in memory
 * as in singleplayer; Fabric's networking state for the connection (the field its mixin adds) says
 * the player accepts every mod channel.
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
                    f.set(addon, everyChannel());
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

    /** The channels of a player whose client side runs in Copperbrew: all of them. */
    static java.util.Set<net.minecraft.resources.Identifier> everyChannel() {
        return new HashSet<>() {
            @Override
            public boolean contains(Object o) {
                return true;
            }
        };
    }

    @Override
    public void send(Packet<?> packet) {
        BridgeClient client = bridge.client();
        if (client != null && client.serverPlayer() == player) {
            client.fromServer(packet);
        }
    }

    @Override
    public void send(Packet<?> packet, io.netty.channel.ChannelFutureListener listener) {
        send(packet);
    }
}
