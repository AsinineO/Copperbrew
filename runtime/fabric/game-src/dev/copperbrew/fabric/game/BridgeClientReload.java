package dev.copperbrew.fabric.game;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.PreparableReloadListener;

/**
 * The mods' client resource loaders, run once over the mods' own assets, as Minecraft runs them when
 * it loads resources at start. Mods read client data files this way (where a block shows its items,
 * colours, layouts); Horizon draws the vanilla resources itself, so only the mods' loaders run.
 *
 * <p>NeoForge mods add theirs on {@code AddClientReloadListenersEvent}; Fabric mods register theirs
 * with Fabric API's resource loader. Either front end finds what its loader has and skips the other.
 */
final class BridgeClientReload {
    private BridgeClientReload() {
    }

    private static boolean done;

    static synchronized void runOnce() {
        if (done) {
            return;
        }
        done = true;
        List<PreparableReloadListener> listeners = new ArrayList<>();
        listeners.addAll(neoForgeListeners());
        listeners.addAll(fabricListeners());
        if (listeners.isEmpty()) {
            return;
        }
        var resources = new BridgeResources();
        Executor now = Runnable::run;
        int failed = 0;
        // One at a time, so one loader's failure leaves the others' data in place.
        for (PreparableReloadListener listener : listeners) {
            try {
                injectContext(listener);
                net.minecraft.server.packs.resources.SimpleReloadInstance
                        .of(resources, List.of(listener), now, now, CompletableFuture.completedFuture(net.minecraft.util.Unit.INSTANCE))
                        .done().join();
            } catch (RuntimeException | LinkageError e) {
                failed++;
                System.err.println("Copperbrew: client resource loader " + name(listener) + " failed: " + e);
            }
        }
        System.err.println("Copperbrew: ran " + (listeners.size() - failed) + " of " + listeners.size() + " mod client resource loaders");
    }

    private static String name(PreparableReloadListener listener) {
        try {
            return listener.getName();
        } catch (RuntimeException | LinkageError e) {
            return listener.getClass().getName();
        }
    }

    /** NeoForge's loaders that read conditions or registries are given them, as NeoForge does. */
    private static void injectContext(PreparableReloadListener listener) {
        try {
            Class<?> aware = Class.forName("net.neoforged.neoforge.resource.ContextAwareReloadListener");
            if (!aware.isInstance(listener)) {
                return;
            }
            Class<?> context = Class.forName("net.neoforged.neoforge.common.conditions.ICondition$IContext");
            Object empty = context.getField("EMPTY").get(null);
            aware.getMethod("injectContext", context, net.minecraft.core.HolderLookup.Provider.class)
                    .invoke(listener, empty, HorizonExport.registries());
        } catch (ClassNotFoundException e) {
            // Not NeoForge.
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("Copperbrew: no context for client resource loader " + name(listener) + ": " + e);
        }
    }

    /**
     * Posts {@code AddClientReloadListenersEvent} with stand-ins for Minecraft's own loaders (mods
     * order theirs after those by name), and returns what the mods added, in NeoForge's order.
     */
    @SuppressWarnings("unchecked")
    private static List<PreparableReloadListener> neoForgeListeners() {
        Class<?> eventType;
        try {
            eventType = Class.forName("net.neoforged.neoforge.client.event.AddClientReloadListenersEvent");
        } catch (ClassNotFoundException e) {
            return List.of();
        }
        try {
            Class<?> sorted = Class.forName("net.neoforged.neoforge.event.SortedReloadListenerEvent");
            Object event = Allocate.instance(eventType);
            Map<Identifier, PreparableReloadListener> registry = new LinkedHashMap<>();
            Map<PreparableReloadListener, Identifier> keys = new IdentityHashMap<>();
            com.google.common.graph.MutableGraph<PreparableReloadListener> graph = com.google.common.graph.GraphBuilder.directed()
                    .nodeOrder(com.google.common.graph.ElementOrder.insertion()).build();
            List<PreparableReloadListener> standIns = new ArrayList<>();
            PreparableReloadListener last = null;
            for (Field field : Class.forName("net.neoforged.neoforge.client.resources.VanillaClientListeners").getFields()) {
                if (field.getType() != Identifier.class || !java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Identifier id = (Identifier) field.get(null);
                PreparableReloadListener standIn = new StandIn(id);
                registry.put(id, standIn);
                keys.put(standIn, id);
                graph.addNode(standIn);
                standIns.add(standIn);
                last = standIn;
            }
            set(sorted, event, "registry", registry);
            set(sorted, event, "keys", keys);
            set(sorted, event, "graph", graph);
            set(sorted, event, "lastVanilla", last);
            Class<?> modLoader = Class.forName("net.neoforged.fml.ModLoader");
            modLoader.getMethod("postEvent", Class.forName("net.neoforged.bus.api.Event")).invoke(null, event);
            List<PreparableReloadListener> order = new ArrayList<>();
            try {
                // NeoForge's own sort, honouring the dependencies the mods declared.
                var sort = Class.forName("net.neoforged.neoforge.resource.ReloadListenerSort").getMethod("sort", sorted);
                order.addAll((List<PreparableReloadListener>) sort.invoke(null, event));
            } catch (ReflectiveOperationException | RuntimeException e) {
                order.addAll(registry.values());
            }
            order.removeIf(l -> l instanceof StandIn);
            return order;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the mods' client resource loaders could not be gathered: " + e);
            return List.of();
        }
    }

    /** What Fabric mods registered with Fabric API for client resources. */
    @SuppressWarnings("unchecked")
    private static List<PreparableReloadListener> fabricListeners() {
        try {
            Class<?> impl = Class.forName("net.fabricmc.fabric.impl.resource.ResourceLoaderImpl");
            Object client = impl.getMethod("get", net.minecraft.server.packs.PackType.class)
                    .invoke(null, net.minecraft.server.packs.PackType.CLIENT_RESOURCES);
            Field added = impl.getDeclaredField("addedReloaders");
            added.setAccessible(true);
            return new ArrayList<>(((Map<Identifier, PreparableReloadListener>) added.get(client)).values());
        } catch (ClassNotFoundException e) {
            return List.of();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: Fabric's client resource loaders could not be gathered: " + e);
            return List.of();
        }
    }

    private static void set(Class<?> owner, Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    /** Stands for one of Minecraft's loaders (Horizon does that work): loads nothing. */
    private record StandIn(Identifier id) implements PreparableReloadListener {
        @Override
        public CompletableFuture<Void> reload(SharedState state, Executor prepare, PreparationBarrier barrier, Executor apply) {
            return barrier.wait(null).thenRun(() -> { });
        }

        @Override
        public String getName() {
            return "vanilla " + id;
        }
    }
}
