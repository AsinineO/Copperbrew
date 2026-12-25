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
        BridgeClient.set(ServerGamePacketListenerImpl.class, connection, "player", player); // Minecraft's own, which mods read
        setFabricAddon(connection);
        setChannel(connection);
        setNeoForgeConnectionType(connection);
        return connection;
    }

    /**
     * On NeoForge, the kind of client at the other end (a field NeoForge adds to the listener,
     * set from the login handshake): a NeoForge client, as the mods' client side is. NeoForge
     * sends a NeoForge client its own payloads only (the recipes the mods sync).
     */
    private static void setNeoForgeConnectionType(BridgeConnection listener) {
        try {
            Class<?> type = Class.forName("net.neoforged.neoforge.network.connection.ConnectionType");
            Object neoForge = null;
            for (Object constant : type.getEnumConstants()) {
                if (((Enum<?>) constant).name().equals("NEOFORGE")) {
                    neoForge = constant;
                }
            }
            for (Class<?> c = listener.getClass(); c != null && neoForge != null; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (f.getType() == type && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        f.set(listener, neoForge);
                    }
                }
            }
        } catch (ClassNotFoundException notNeoForge) {
            // Fabric has no such field.
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("Copperbrew: the connection's NeoForge type not set: " + e);
        }
    }

    /**
     * A network connection in memory (Netty's embedded channel, nothing sent anywhere): the loaders
     * keep a connection's state on its channel, such as the channels NeoForge agreed with the
     * client, which here are all of them, as the mods' client side runs in Copperbrew.
     */
    private static void setChannel(BridgeConnection listener) throws ReflectiveOperationException {
        var connection = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND);
        Field channel = net.minecraft.network.Connection.class.getDeclaredField("channel");
        channel.setAccessible(true);
        channel.set(connection, new io.netty.channel.embedded.EmbeddedChannel());
        Field field = net.minecraft.server.network.ServerCommonPacketListenerImpl.class.getDeclaredField("connection");
        field.setAccessible(true);
        field.set(listener, connection);
        try {
            Class<?> setup = Class.forName("net.neoforged.neoforge.network.registration.NetworkPayloadSetup");
            Class<?> networkChannel = Class.forName("net.neoforged.neoforge.network.registration.NetworkChannel");
            var make = networkChannel.getConstructor(net.minecraft.resources.Identifier.class, String.class);
            java.util.Map<Object, Object> every = new java.util.HashMap<>() {
                @Override
                public boolean containsKey(Object key) {
                    return true;
                }

                @Override
                public Object get(Object key) {
                    try {
                        return key instanceof net.minecraft.resources.Identifier id ? make.newInstance(id, "") : null;
                    } catch (ReflectiveOperationException e) {
                        return null;
                    }
                }
            };
            java.util.Map<Object, Object> byProtocol = new java.util.HashMap<>();
            for (var protocol : net.minecraft.network.ConnectionProtocol.values()) {
                byProtocol.put(protocol, every);
            }
            Object payloads = setup.getConstructor(java.util.Map.class).newInstance(byProtocol);
            Class.forName("net.neoforged.neoforge.network.registration.ChannelAttributes")
                    .getMethod("setPayloadSetup", net.minecraft.network.Connection.class, setup)
                    .invoke(null, connection, payloads);
        } catch (ClassNotFoundException notNeoForge) {
            // Fabric: its state is the field setFabricAddon fills.
        }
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
        if (packet instanceof net.minecraft.network.protocol.game.ClientboundCooldownPacket cooldown) {
            bridge.toPlayer(player, "cooldown", o -> {
                o.addProperty("group", cooldown.cooldownGroup().toString());
                o.addProperty("ticks", cooldown.duration());
            });
        }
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
