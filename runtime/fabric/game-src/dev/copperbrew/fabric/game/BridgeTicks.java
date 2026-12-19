package dev.copperbrew.fabric.game;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

/**
 * The loaders' tick events, fired as Minecraft's server fires them each tick: the server's tick
 * around everything, each level's around its world, each player's around the player. Many mods do
 * their work there (checks near players, timers, a mod's own world rules). NeoForge's are fired
 * through its {@code EventHooks}; Fabric API's through {@code ServerTickEvents} (it has no player
 * tick event: Fabric mods patch the player's tick themselves).
 *
 * A mod's handler that fails is logged once for each kind of failure and the tick goes on, as one
 * mod's broken handler should not stop every other mod's.
 */
final class BridgeTicks {
    private BridgeTicks() {
    }

    private static final BooleanSupplier HAS_TIME = () -> true;
    private static final Set<String> REPORTED = new HashSet<>();

    private static Class<?> neoHooks;
    private static Object fabricServerStart, fabricServerEnd, fabricWorldStart, fabricWorldEnd;
    private static Method fabricServerStartCall, fabricServerEndCall, fabricWorldStartCall, fabricWorldEndCall;
    private static boolean looked;

    private static void look() {
        if (looked) {
            return;
        }
        looked = true;
        try {
            neoHooks = Class.forName("net.neoforged.neoforge.event.EventHooks");
        } catch (ClassNotFoundException | LinkageError notNeoForge) {
            neoHooks = null;
        }
        try {
            Class<?> events = Class.forName("net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents");
            Method invoker = Class.forName("net.fabricmc.fabric.api.event.Event").getMethod("invoker");
            fabricServerStart = invoker.invoke(events.getField("START_SERVER_TICK").get(null));
            fabricServerEnd = invoker.invoke(events.getField("END_SERVER_TICK").get(null));
            fabricWorldStart = invoker.invoke(events.getField("START_WORLD_TICK").get(null));
            fabricWorldEnd = invoker.invoke(events.getField("END_WORLD_TICK").get(null));
            fabricServerStartCall = only(fabricServerStart.getClass().getInterfaces()[0]);
            fabricServerEndCall = only(fabricServerEnd.getClass().getInterfaces()[0]);
            fabricWorldStartCall = only(fabricWorldStart.getClass().getInterfaces()[0]);
            fabricWorldEndCall = only(fabricWorldEnd.getClass().getInterfaces()[0]);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError notFabricApi) {
            fabricServerStart = null;
        }
    }

    /** The one abstract method of a callback interface. */
    private static Method only(Class<?> callback) {
        for (Method m : callback.getMethods()) {
            if (java.lang.reflect.Modifier.isAbstract(m.getModifiers())) {
                return m;
            }
        }
        throw new IllegalStateException("no callback method in " + callback);
    }

    private static void neo(String name, Class<?>[] types, Object... args) {
        if (neoHooks == null) {
            return;
        }
        try {
            neoHooks.getMethod(name, types).invoke(null, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            report(name, e.getCause());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            report(name, e);
        }
    }

    private static void fabric(Object invoker, Method call, Object arg) {
        if (invoker == null) {
            return;
        }
        try {
            call.invoke(invoker, arg);
        } catch (java.lang.reflect.InvocationTargetException e) {
            report(call.getName(), e.getCause());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            report(call.getName(), e);
        }
    }

    private static void report(String event, Throwable e) {
        StackTraceElement where = e.getStackTrace().length > 0 ? e.getStackTrace()[0] : null;
        if (REPORTED.add(event + e.getClass().getName() + where)) {
            System.err.println("Copperbrew: a mod's " + event + " handler failed (logged once): " + e
                    + (where == null ? "" : " at " + where));
        }
    }

    static void serverStart(MinecraftServer server) {
        look();
        neo("fireServerTickPre", new Class<?>[] {BooleanSupplier.class, MinecraftServer.class}, HAS_TIME, server);
        fabric(fabricServerStart, fabricServerStartCall, server);
    }

    static void serverEnd(MinecraftServer server) {
        look();
        neo("fireServerTickPost", new Class<?>[] {BooleanSupplier.class, MinecraftServer.class}, HAS_TIME, server);
        fabric(fabricServerEnd, fabricServerEndCall, server);
    }

    static void levelStart(Level level) {
        look();
        neo("fireLevelTickPre", new Class<?>[] {Level.class, BooleanSupplier.class}, level, HAS_TIME);
        fabric(fabricWorldStart, fabricWorldStartCall, level);
    }

    static void levelEnd(Level level) {
        look();
        neo("fireLevelTickPost", new Class<?>[] {Level.class, BooleanSupplier.class}, level, HAS_TIME);
        fabric(fabricWorldEnd, fabricWorldEndCall, level);
    }

    static void playerStart(Player player) {
        look();
        neo("firePlayerTickPre", new Class<?>[] {Player.class}, player);
    }

    static void playerEnd(Player player) {
        look();
        neo("firePlayerTickPost", new Class<?>[] {Player.class}, player);
    }
}
