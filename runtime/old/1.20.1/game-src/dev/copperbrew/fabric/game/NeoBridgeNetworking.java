package dev.copperbrew.fabric.game;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.network.NetworkHooks;

/** The bridge's networking under Forge: its channels, and those of Fabric's mods (Connector), handed what the other side sent. */
final class NeoBridgeNetworking implements BridgeNetworking {
    @Override
    public Storages.Items items(BridgeLevel level, net.minecraft.core.BlockPos pos, net.minecraft.world.level.block.state.BlockState state,
            net.minecraft.world.level.block.entity.BlockEntity entity, net.minecraft.core.Direction side) {
        var all = entity == null ? null : entity.getCapability(net.minecraftforge.common.capabilities.ForgeCapabilities.ITEM_HANDLER, side).orElse(null);
        return all == null ? null : new Handler(all);
    }

    private record Handler(net.minecraftforge.items.IItemHandler all) implements Storages.Items {
        public int size() {
            return all.getSlots();
        }

        public ItemStack get(int slot) {
            return all.getStackInSlot(slot);
        }

        public int limit(int slot) {
            return all.getSlotLimit(slot);
        }

        public ItemStack insert(int slot, ItemStack stack, boolean simulate) {
            return all.insertItem(slot, stack, simulate);
        }

        public ItemStack extract(int slot, int count) {
            return all.extractItem(slot, count, false);
        }
    }

    @Override
    public boolean receiveOnClient(Payload payload, BridgeClient client) {
        ClientPacketListener end = (ClientPacketListener) client.listener();
        return fabric("client.ClientNetworkingImpl", payload, packet -> end.getConnection().send(packet), false, Minecraft.getInstance(), end)
                || NetworkHooks.onCustomPayload(payload.toClient(), end.getConnection());
    }

    @Override
    public boolean receiveOnServer(Payload payload, BridgeClient client) {
        BridgePlayer player = client.serverSidePlayer();
        return fabric("server.ServerNetworkingImpl", payload, player.connection::send, true, player.getServer(), player, player.connection)
                || NetworkHooks.onCustomPayload(payload.toServer(), player.connection.connection);
    }

    /** Fabric API's own mixins ask a connection made its way; here its list of receivers is asked itself. */
    private static boolean fabric(String side, Payload payload, Consumer<Packet<?>> send, boolean toClient, Object... first) {
        try {
            ClassLoader loader = NeoBridgeNetworking.class.getClassLoader();
            Object all;
            try {
                all = Class.forName("net.fabricmc.fabric.impl.networking." + side, true, loader).getField("PLAY").get(null);
            } catch (ClassNotFoundException noFabric) {
                return false;
            }
            Object receiver = all.getClass().getMethod("getHandler", ResourceLocation.class).invoke(all, payload.id());
            if (receiver == null) {
                return false;
            }
            InvocationHandler sender = (proxy, method, args) -> {
                if (method.isDefault()) {
                    return InvocationHandler.invokeDefault(proxy, method, args);
                }
                if (method.getName().equals("createPacket")) {
                    Payload answer = new Payload((ResourceLocation) args[0], (FriendlyByteBuf) args[1]);
                    return toClient ? answer.toClient() : answer.toServer();
                }
                if (method.getName().equals("sendPacket")) {
                    send.accept((Packet<?>) args[0]);
                    return null;
                }
                return method.invoke(send, args);
            };
            Class<?> senders = Class.forName("net.fabricmc.fabric.api.networking.v1.PacketSender", true, loader);
            for (Class<?> kind : receiver.getClass().getInterfaces()) {
                for (Method receive : kind.getMethods()) {
                    if (receive.getName().equals("receive") && receive.getParameterCount() == first.length + 2) {
                        Object[] args = java.util.Arrays.copyOf(first, first.length + 2);
                        args[first.length] = new FriendlyByteBuf(payload.data().slice());
                        args[first.length + 1] = Proxy.newProxyInstance(loader, new Class<?>[] {senders}, sender);
                        receive.invoke(receiver, args);
                        return true;
                    }
                }
            }
            return false;
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof RuntimeException r ? r : new IllegalStateException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
