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
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.capabilities.BlockCapability;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.IBlockCapabilityProvider;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.item.VanillaContainerWrapper;
import net.neoforged.neoforge.transfer.transaction.Transaction;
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

    @Override
    public Storages.Items items(BridgeLevel level, net.minecraft.core.BlockPos pos, net.minecraft.world.level.block.state.BlockState state,
            net.minecraft.world.level.block.entity.BlockEntity entity, net.minecraft.core.Direction side) {
        var all = Capabilities.Item.BLOCK.getCapability(level, pos, state, entity, side);
        return all == null ? null : new Handler(all);
    }

    @Override
    public void offerStorages() {
        offer(Capabilities.Item.BLOCK, (level, pos, state, entity, side) ->
                level.getBlockEntity(pos) instanceof Storages.Far far ? VanillaContainerWrapper.of(far.face(side)) : null);
    }

    @Override
    public void storageMoved(net.minecraft.server.level.ServerLevel level, net.minecraft.core.BlockPos pos) {
        level.invalidateCapabilities(pos);
    }

    /** After the event mods register theirs in: put where that puts them. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T> void offer(BlockCapability<T, net.minecraft.core.Direction> kind, IBlockCapabilityProvider<T, net.minecraft.core.Direction> storage) {
        try {
            Field f = BlockCapability.class.getDeclaredField("providers");
            f.setAccessible(true);
            ((Map) f.get(kind)).put(net.minecraft.world.level.block.Blocks.BEDROCK, java.util.List.of(storage));
        } catch (ReflectiveOperationException e) {
            System.err.println("Copperbrew: other engines' storages are not offered: " + e);
        }
    }

    private record Handler(ResourceHandler<ItemResource> all) implements Storages.Items {
        @Override
        public int size() {
            return all.size();
        }

        @Override
        public ItemStack get(int slot) {
            return all.getResource(slot).toStack(all.getAmountAsInt(slot));
        }

        @Override
        public int limit(int slot) {
            return all.getCapacityAsInt(slot, all.getResource(slot));
        }

        @Override
        public ItemStack insert(int slot, ItemStack stack, boolean simulate) {
            try (var tx = Transaction.openRoot()) {
                ItemStack rest = stack.copy();
                rest.shrink(all.insert(slot, ItemResource.of(stack), stack.getCount(), tx));
                if (!simulate) {
                    tx.commit();
                }
                return rest;
            }
        }

        @Override
        public ItemStack extract(int slot, int count) {
            try (var tx = Transaction.openRoot()) {
                var what = all.getResource(slot);
                int taken = what.isEmpty() ? 0 : all.extract(slot, what, count, tx);
                tx.commit();
                return what.toStack(taken);
            }
        }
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
