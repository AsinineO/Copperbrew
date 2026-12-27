package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;

/** The loaders' events of Horizon's own living things: one appeared, ticked or died, with what it dropped. */
final class BridgeLives {
    private BridgeLives() {
    }

    private static final Set<String> REPORTED = new HashSet<>();
    private static final String[] HOOKS = {"net.neoforged.neoforge.common.CommonHooks", "net.minecraftforge.common.ForgeHooks"};

    private static Class<?> first(String... names) {
        for (String name : names) {
            try {
                return Class.forName(name);
            } catch (ClassNotFoundException | LinkageError other) {
                // Another loader's, or version's.
            }
        }
        return null;
    }

    private static void failed(String what, Throwable e) {
        Throwable cause = e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
        if (REPORTED.add(what + cause)) {
            System.err.println("Copperbrew: a mod's " + what + " handler failed (logged once): " + cause
                    + (cause.getStackTrace().length == 0 ? "" : " at " + cause.getStackTrace()[0]));
        }
    }

    /** Calls the loader's hook of that name, each argument by its type; null when this loader has none. */
    private static Object hook(String name, Object... args) {
        Class<?> hooks = first(HOOKS);
        for (Method m : hooks == null ? new Method[0] : hooks.getMethods()) {
            Object[] given = new Object[m.getParameterCount()];
            boolean fits = m.getName().equals(name);
            for (int i = 0; fits && i < given.length; i++) {
                Class<?> type = m.getParameterTypes()[i];
                given[i] = type == int.class ? (Object) 0 : null; // looting: shortcut: none is told, the drops are Horizon's
                for (Object arg : args) {
                    if (type.isInstance(arg) || type == boolean.class && arg instanceof Boolean) {
                        given[i] = arg;
                    }
                }
                fits = given[i] != null;
            }
            if (fits) {
                try {
                    return m.invoke(null, given);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    failed(name, e);
                    return null;
                }
            }
        }
        return null;
    }

    /** One of Fabric API's events. */
    private static void fabric(String events, String name, Object... args) {
        Class<?> type = first(events);
        if (type == null) {
            return;
        }
        try {
            Object invoker = Class.forName("net.fabricmc.fabric.api.event.Event").getMethod("invoker").invoke(type.getField(name).get(null));
            for (Class<?> callback : invoker.getClass().getInterfaces()) {
                for (Method m : callback.getMethods()) {
                    if (java.lang.reflect.Modifier.isAbstract(m.getModifiers()) && m.getParameterCount() == args.length) {
                        m.setAccessible(true);
                        m.invoke(invoker, args);
                        return;
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            failed(name, e);
        }
    }

    /** Posts the loader's event of that class, made from these. */
    private static void post(Class<?> event, Object... args) throws ReflectiveOperationException {
        for (var made : event.getConstructors()) {
            if (made.getParameterCount() == args.length) {
                Object bus = first("net.neoforged.neoforge.common.NeoForge", "net.minecraftforge.common.MinecraftForge").getField("EVENT_BUS").get(null);
                Object said = made.newInstance(args);
                for (Method m : bus.getClass().getMethods()) {
                    if (m.getName().equals("post") && m.getParameterCount() == 1) {
                        m.setAccessible(true);
                        m.invoke(bus, said);
                        return;
                    }
                }
            }
        }
    }

    /** A world is there, or about to go ({@code when}: Load or Unload): mods set up and save what they keep of it. */
    static void level(net.minecraft.world.level.Level level, String when) {
        Class<?> event = first("net.neoforged.neoforge.event.level.LevelEvent$" + when, "net.minecraftforge.event.level.LevelEvent$" + when,
                "net.minecraftforge.event.world.WorldEvent$" + when);
        if (event != null) {
            try {
                post(event, level);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                failed("world " + when.toLowerCase(java.util.Locale.ROOT), e);
            }
        } else if (level instanceof net.minecraft.server.level.ServerLevel) { // Fabric API on Forge hears the above
            for (String events : new String[] {"ServerLevelEvents", "ServerWorldEvents"}) {
                fabric("net.fabricmc.fabric.api.event.lifecycle.v1." + events, when.toUpperCase(java.util.Locale.ROOT), BridgeServer.current(), level);
            }
        }
    }

    /** Every world of the server, as one starts or stops. */
    static void levels(String when) {
        BridgeServer server = BridgeServer.current();
        if (when.equals("Load")) {
            LOADED.clear();
            loaded(server.overworld());
            for (var id : HorizonExport.levelStems().keySet()) {
                loaded(world(server, id.toString()));
            }
        } else {
            LOADED.forEach(id -> level(world(server, id), when));
        }
    }

    /** The worlds the mods were told of. */
    private static final java.util.Set<String> LOADED = new java.util.LinkedHashSet<>();

    /** Tells the mods of a world they were not told of yet: another engine's mods made it, and a player is there now. */
    static void loaded(net.minecraft.world.level.Level level) {
        if (LOADED.add(level.dimension().identifier().toString())) {
            level(level, "Load");
        }
    }

    private static net.minecraft.world.level.Level world(BridgeServer server, String id) {
        return id.equals("minecraft:overworld") ? server.overworld() : BridgeLevel.other(((BridgeLevel) server.overworld()).bridge(), id);
    }

    /** The server stops: a world is left for another. */
    static void stopping() {
        BridgeServer server = BridgeServer.current();
        for (String when : new String[] {"Stopping", "Stopped"}) {
            Class<?> event = first("net.neoforged.neoforge.event.server.Server" + when + "Event", "net.minecraftforge.event.server.Server" + when + "Event",
                    "net.minecraftforge.fml.event.server.FMLServer" + when + "Event");
            if (event != null) {
                try {
                    post(event, server);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    failed("server " + when, e);
                }
            } else {
                fabric("net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents", "SERVER_" + when.toUpperCase(java.util.Locale.ROOT), server);
            }
            if (when.equals("Stopping")) {
                levels("Unload");
            }
        }
    }

    /** One is seen for the first time. */
    static void joined(Entity entity, BridgeLevel level) {
        // shortcut: a mod that keeps one from appearing is not heard; ask as Horizon's own spawns when one is seen to
        Class<?> event = first("net.neoforged.neoforge.event.entity.EntityJoinLevelEvent", "net.minecraftforge.event.entity.EntityJoinLevelEvent",
                "net.minecraftforge.event.entity.EntityJoinWorldEvent");
        if (event != null) {
            try {
                post(event, entity, level);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                failed("entity joining", e);
            }
        }
        fabric("net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents", "ENTITY_LOAD", entity, level);
    }

    /** A living thing or a player died: the mods take, change or add drops. */
    static void died(BridgeLevel level, BridgePlayer player, JsonObject request, JsonObject done) {
        JsonArray told = new JsonArray();
        for (String who : new String[] {"entity", "killer"}) {
            if (request.get(who) instanceof JsonObject) {
                told.add(request.get(who));
            }
        }
        if (player != null) {
            BridgeCreatures.enter(List.of(player));
        }
        BridgeNeighbours.load(level, told);
        try {
            boolean ofPlayer = !(request.get("entity") instanceof JsonObject);
            Entity dead = ofPlayer ? player : BridgeNeighbours.here(request.getAsJsonObject("entity").get("id").getAsInt());
            if (!(dead instanceof LivingEntity)) {
                return;
            }
            LivingEntity living = (LivingEntity) dead;
            Entity killer = !request.has("attacker") || request.get("attacker").isJsonNull() ? null
                    : request.get("killer") instanceof JsonObject ? BridgeNeighbours.here(request.getAsJsonObject("killer").get("id").getAsInt())
                    : ofPlayer ? null : player;
            var source = BridgeCreatures.damage(level, request.get("type").getAsString(), killer);
            living.setHealth(0);
            hook("onLivingDeath", living, source);
            fabric("net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents", "AFTER_DEATH", living, source);
            List<ItemEntity> were = new ArrayList<>(); // null for one this game cannot hold
            List<ItemStack> stacks = new ArrayList<>();
            ArrayList<ItemEntity> drops = new ArrayList<>();
            for (JsonElement drop : request.getAsJsonArray("drops")) {
                ItemStack stack = drop.isJsonNull() ? ItemStack.EMPTY : BridgePlayer.decode(drop.getAsString());
                ItemEntity item = stack.isEmpty() ? null : new ItemEntity(level, dead.getX(), dead.getY(), dead.getZ(), stack);
                were.add(item);
                stacks.add(stack.copy());
                if (item != null) {
                    drops.add(item);
                }
            }
            boolean none = Boolean.TRUE.equals(hook("onLivingDrops", living, source, drops, request.get("recently_hit").getAsBoolean()));
            JsonArray taken = new JsonArray();
            JsonArray added = new JsonArray();
            for (int i = 0; i < were.size(); i++) {
                ItemEntity item = were.get(i);
                if (none || item != null && !(drops.contains(item) && ItemStack.matches(item.getItem(), stacks.get(i)))) {
                    taken.add(i);
                } else {
                    drops.remove(item);
                }
            }
            for (ItemEntity item : drops) {
                if (!none && !item.getItem().isEmpty()) {
                    added.add(BridgePlayer.encode(item.getItem()));
                }
            }
            done.add("taken", taken);
            done.add("added", added);
        } finally {
            BridgeNeighbours.clear();
            BridgeCreatures.enter(List.of());
        }
    }
}
