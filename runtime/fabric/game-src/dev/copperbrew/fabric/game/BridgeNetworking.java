package dev.copperbrew.fabric.game;

import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * A loader's own networking, which mods register their payload handlers with: the bridge hands it
 * what one side sent the other. Each front end has its own; the Fabric front end's speaks to Fabric
 * API's networking, found by name so the shared game side builds without it.
 */
public interface BridgeNetworking {
    /** Runs the client side's handler for a payload the server sent: false when none is registered. */
    boolean receiveOnClient(CustomPacketPayload payload, BridgeClient client);

    /** Runs the server side's handler for a payload the client sent: false when none is registered. */
    boolean receiveOnServer(CustomPacketPayload payload, BridgeClient client);

    /** The loader's own item storage of a block, from one side; null where it has none that is not Minecraft's kind. */
    default Storages.Items items(BridgeLevel level, net.minecraft.core.BlockPos pos, net.minecraft.world.level.block.state.BlockState state,
            net.minecraft.world.level.block.entity.BlockEntity entity, net.minecraft.core.Direction side) {
        return null;
    }

    /** Tells the loader that bedrock may be another engine's storage ({@link Storages.Far}), where its mods do not ask the block entity. */
    default void offerStorages() {
    }

    /** Another engine's storage may have come or gone at {@code pos}: what the loader remembers of it no longer holds. */
    default void storageMoved(net.minecraft.server.level.ServerLevel level, net.minecraft.core.BlockPos pos) {
    }

    static BridgeNetworking get() {
        return Holder.current;
    }

    static void use(BridgeNetworking networking) {
        Holder.current = networking;
    }

    final class Holder {
        private static volatile BridgeNetworking current = find();

        private Holder() {
        }

        private static BridgeNetworking find() {
            // The front end's own: Fabric API's, or NeoForge's (each built only into its front end).
            for (String name : new String[] {"dev.copperbrew.fabric.game.FabricBridgeNetworking",
                    "dev.copperbrew.fabric.game.NeoBridgeNetworking"}) {
                try {
                    return (BridgeNetworking) Class.forName(name).getDeclaredConstructor().newInstance();
                } catch (ReflectiveOperationException | LinkageError e) {
                    // Not this front end.
                }
            }
            {
                return new BridgeNetworking() {
                    @Override
                    public boolean receiveOnClient(CustomPacketPayload payload, BridgeClient client) {
                        return false;
                    }

                    @Override
                    public boolean receiveOnServer(CustomPacketPayload payload, BridgeClient client) {
                        return false;
                    }
                };
            }
        }
    }
}
