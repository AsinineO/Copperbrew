package dev.copperbrew.fabric.game;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.network.ConfigurationTask;
import net.minecraft.world.entity.player.Player;
import net.neoforged.neoforge.common.extensions.ICommonPacketListener;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.handling.IPayloadHandler;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

/**
 * The bridge's networking under NeoForge: the handlers mods registered with NeoForge's payload
 * registrar, run with a context for the side they run on. Both sides are in this process, as in
 * singleplayer, so work a handler queues runs at once, on the thread the bridge call is on.
 */
final class NeoBridgeNetworking implements BridgeNetworking {
    private static Map<Identifier, IPayloadHandler<?>> handlers(String field) {
        try {
            Field f = NetworkRegistry.class.getDeclaredField(field);
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<ConnectionProtocol, Map<Identifier, IPayloadHandler<?>>> all =
                    (Map<ConnectionProtocol, Map<Identifier, IPayloadHandler<?>>>) f.get(null);
            Map<Identifier, IPayloadHandler<?>> play = all.get(ConnectionProtocol.PLAY);
            return play == null ? Map.of() : play;
        } catch (ReflectiveOperationException e) {
            return Map.of();
        }
    }

    @Override
    public boolean receiveOnClient(CustomPacketPayload payload, BridgeClient client) {
        return run(handlers("CLIENTBOUND_HANDLERS"), payload, new Context(client, true));
    }

    @Override
    public boolean receiveOnServer(CustomPacketPayload payload, BridgeClient client) {
        return run(handlers("SERVERBOUND_HANDLERS"), payload, new Context(client, false));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean run(Map<Identifier, IPayloadHandler<?>> handlers, CustomPacketPayload payload, Context context) {
        IPayloadHandler handler = handlers.get(payload.type().id());
        if (handler == null) {
            return false;
        }
        handler.handle(payload, context);
        return true;
    }

    /** NeoForge's payload context for one side of the local player's connection. */
    private static final class Context implements IPayloadContext {
        private final BridgeClient client;
        private final boolean onClient;

        Context(BridgeClient client, boolean onClient) {
            this.client = client;
            this.onClient = onClient;
        }

        @Override
        public ICommonPacketListener listener() {
            Object listener = onClient ? client.listener() : client.serverSidePlayer().connection;
            return (ICommonPacketListener) listener;
        }

        @Override
        public Player player() {
            return onClient ? client.clientPlayer() : client.serverSidePlayer();
        }

        @Override
        public void reply(CustomPacketPayload payload) {
            client.send(payload, onClient);
        }

        @Override
        public void disconnect(net.minecraft.network.chat.Component reason) {
            System.err.println("Copperbrew: a mod asked to disconnect the player: " + reason.getString());
        }

        @Override
        public CompletableFuture<Void> enqueueWork(Runnable task) {
            try {
                task.run();
                return CompletableFuture.completedFuture(null);
            } catch (RuntimeException e) {
                return CompletableFuture.failedFuture(e);
            }
        }

        @Override
        public <T> CompletableFuture<T> enqueueWork(Supplier<T> task) {
            try {
                return CompletableFuture.completedFuture(task.get());
            } catch (RuntimeException e) {
                return CompletableFuture.failedFuture(e);
            }
        }

        @Override
        public PacketFlow flow() {
            return onClient ? PacketFlow.CLIENTBOUND : PacketFlow.SERVERBOUND;
        }

        @Override
        public ConnectionProtocol protocol() {
            return ConnectionProtocol.PLAY;
        }

        @Override
        public void handle(CustomPacketPayload payload) {
            BridgeNetworking net = BridgeNetworking.get();
            if (onClient) {
                net.receiveOnClient(payload, client);
            } else {
                net.receiveOnServer(payload, client);
            }
        }

        @Override
        public void finishCurrentTask(ConfigurationTask.Type type) {
        }
    }
}
