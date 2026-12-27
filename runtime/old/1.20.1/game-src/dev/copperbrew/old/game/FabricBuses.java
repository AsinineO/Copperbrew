package dev.copperbrew.old.game;

import java.util.List;
import java.util.function.Consumer;
import net.minecraftforge.eventbus.api.BusBuilder;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.event.IModBusEvent;
import net.minecraftforge.forgespi.language.IModInfo;
import net.minecraftforge.registries.NewRegistryEvent;
import net.minecraftforge.registries.RegisterEvent;

/**
 * Forge and Fabric mods of one game share Architectury, a library with an edition for each loader: Forge's is the
 * one that can serve both. It adds what a mod registers through that mod's own Forge event bus, and Connector
 * gives Fabric mods none. Here they get one, which hears what the library's own hears.
 */
final class FabricBuses {
    private FabricBuses() {
    }

    /** Before the mods load. */
    static void give() {
        try {
            var library = Class.forName("dev.architectury.platform.forge.EventBuses");
            IEventBus ours = BusBuilder.builder().markerType(IModBusEvent.class).build();
            var register = library.getMethod("registerModEventBus", String.class, IEventBus.class);
            var fabrics = (List<?>) Class.forName("org.sinytra.connector.loader.ConnectorEarlyLoader").getMethod("getConnectorMods").invoke(null);
            for (Object mod : fabrics) {
                register.invoke(null, ((IModInfo) mod).getModId(), ours);
            }
            Consumer<IEventBus> hear = theirs -> {
                theirs.addListener(EventPriority.NORMAL, false, NewRegistryEvent.class, ours::post);
                theirs.addListener(EventPriority.NORMAL, false, RegisterEvent.class, ours::post);
            };
            library.getMethod("onRegistered", String.class, Consumer.class).invoke(null, "architectury", hear);
        } catch (ClassNotFoundException e) {
            // Not both here.
        } catch (ReflectiveOperationException | LinkageError e) {
            System.err.println("Copperbrew: Fabric mods that register through Architectury may not start: " + e);
        }
    }
}
