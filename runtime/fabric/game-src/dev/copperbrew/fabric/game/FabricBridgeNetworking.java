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

    /** Fabric API's own item storage (the Transfer API), which its mods offer beside or instead of Minecraft's containers. */
    @Override
    public Storages.Items items(BridgeLevel level, net.minecraft.core.BlockPos pos, net.minecraft.world.level.block.state.BlockState state,
            net.minecraft.world.level.block.entity.BlockEntity entity, net.minecraft.core.Direction side) {
        if (entity instanceof net.minecraft.world.Container) {
            return null; // slot by slot, as Minecraft's
        }
        try {
            Object all = call(LOOKUP, "find", Class.forName(API + "item.ItemStorage").getField("SIDED").get(null), level, pos, state, entity, side);
            return all == null ? null : new Transfer(all);
        } catch (ClassNotFoundException e) {
            return null; // no Fabric API
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final String API = "net.fabricmc.fabric.api.transfer.v1.";
    private static final String LOOKUP = "net.fabricmc.fabric.api.lookup.v1.block.BlockApiLookup";
    private static final String STORAGE = API + "storage.Storage";
    private static final String VIEW = API + "storage.StorageView";
    private static final String VARIANT = API + "item.ItemVariant";
    private static final java.util.Map<String, java.lang.reflect.Method> METHODS = new java.util.concurrent.ConcurrentHashMap<>();

    private static Object call(String type, String name, Object on, Object... with) {
        try {
            var method = METHODS.get(type + name + with.length);
            if (method == null) {
                for (var m : Class.forName(type).getMethods()) {
                    // The one of its name and count; ItemVariant.of and toStack with one take a stack and a number.
                    if (m.getName().equals(name) && m.getParameterCount() == with.length && !m.isBridge()
                            && (with.length != 1 || !name.equals("of") || m.getParameterTypes()[0] == net.minecraft.world.item.ItemStack.class)) {
                        method = m;
                    }
                }
                METHODS.put(type + name + with.length, method);
            }
            return method.invoke(on, with);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() instanceof RuntimeException r ? r : new IllegalStateException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Does {@code what} in a transaction of its own, which stays only when {@code keep}. */
    private static int moved(boolean keep, java.util.function.Function<Object, Object> what) {
        Object tx = call(API + "transaction.Transaction", "openOuter", null);
        try {
            int moved = (int) (long) what.apply(tx);
            if (keep) {
                call(API + "transaction.Transaction", "commit", tx);
            }
            return moved;
        } finally {
            call(API + "transaction.Transaction", "close", tx);
        }
    }

    /** A Fabric storage as slots: one for each of its views to look at and take from, and a last empty one that takes what the whole storage does. */
    private static final class Transfer implements Storages.Items {
        private final Object all;
        private final java.util.List<Object> views = new java.util.ArrayList<>();

        Transfer(Object all) {
            this.all = all;
            ((Iterable<?>) all).forEach(views::add);
        }

        @Override
        public int size() {
            return views.size() + 1;
        }

        @Override
        public net.minecraft.world.item.ItemStack get(int slot) {
            if (slot >= views.size() || (boolean) call(VIEW, "isResourceBlank", views.get(slot))) {
                return net.minecraft.world.item.ItemStack.EMPTY;
            }
            long amount = (long) call(VIEW, "getAmount", views.get(slot));
            return (net.minecraft.world.item.ItemStack) call(VARIANT, "toStack", call(VIEW, "getResource", views.get(slot)), (int) Math.min(amount, Integer.MAX_VALUE));
        }

        @Override
        public int limit(int slot) {
            return slot >= views.size() ? 64 : (int) Math.min((long) call(VIEW, "getCapacity", views.get(slot)), Integer.MAX_VALUE);
        }

        @Override
        public net.minecraft.world.item.ItemStack insert(int slot, net.minecraft.world.item.ItemStack stack, boolean simulate) {
            if (slot < views.size() || stack.isEmpty()) {
                return stack;
            }
            Object what = call(VARIANT, "of", null, stack);
            int in = moved(!simulate, tx -> call(STORAGE, "insert", all, what, (long) stack.getCount(), tx));
            return stack.copyWithCount(stack.getCount() - in);
        }

        @Override
        public net.minecraft.world.item.ItemStack extract(int slot, int count) {
            if (slot >= views.size() || count <= 0 || (boolean) call(VIEW, "isResourceBlank", views.get(slot))) {
                return net.minecraft.world.item.ItemStack.EMPTY;
            }
            Object what = call(VIEW, "getResource", views.get(slot));
            int out = moved(true, tx -> call(VIEW, "extract", views.get(slot), what, (long) count, tx));
            return (net.minecraft.world.item.ItemStack) call(VARIANT, "toStack", what, out);
        }
    }
}
