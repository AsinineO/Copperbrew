package dev.copperbrew.fabric.game;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.SavedDataStorage;

/**
 * The server a mod's code finds behind a {@link BridgeLevel}: Horizon runs the real one; this
 * answers what mods ask a server for. Its saved data (a mod's {@code SavedData}, such as Waystones'
 * list of waystones) is kept in {@code data/} of the folder Horizon names, as Minecraft keeps it in
 * the world's {@code data/}.
 *
 * <p>Allocated without a constructor, like {@link BridgeLevel}; the fields Minecraft's own final
 * methods read ({@code overworld()} reads {@code levels}) are set here.
 */
public class BridgeServer extends DedicatedServer {
    /** Names this run's own folders: the process's number would do, but Java 8 cannot ask for it. */
    private static final String RUN = java.util.UUID.randomUUID().toString();

    private SavedDataStorage storage;
    private RegistryAccess.Frozen registries;
    private BridgePlayerList players;
    private net.minecraft.server.ServerScoreboard scoreboard;

    @SuppressWarnings("unused")
    private BridgeServer() {
        super(null, null, null, null, null, null, null, null, null, null);
        throw new AssertionError("allocated by BridgeServer.create, never constructed");
    }

    static BridgeServer create(Bridge bridge, Path folder, HolderLookup.Provider lookup) throws Exception {
        BridgeServer server = Allocate.instance(BridgeServer.class);
        Path data = folder.resolve("data");
        Files.createDirectories(data);
        server.storage = new SavedDataStorage(data, DataFixers.getDataFixer(), lookup);
        server.registries = HorizonExport.registries();
        Map<ResourceKey<Level>, ServerLevel> levels = new LinkedHashMap<>();
        set(server, "levels", levels);
        set(server, "savedDataStorage", server.storage);
        // The world's data as a server loads it (recipes, loot, advancements...): vanilla's server
        // reads it from this private field, as NeoForge's getServerResources does.
        Object resources = HorizonExport.serverResources();
        if (resources != null) {
            set(server, "resources", resources);
        }
        // The world's settings, as a new world has them.
        set(server, "worldData", new net.minecraft.world.level.storage.PrimaryLevelData(
                new net.minecraft.world.level.LevelSettings("world", net.minecraft.world.level.GameType.SURVIVAL,
                        net.minecraft.world.level.LevelSettings.DifficultySettings.DEFAULT, true,
                        net.minecraft.world.level.WorldDataConfiguration.DEFAULT),
                net.minecraft.world.level.storage.PrimaryLevelData.SpecialWorldProperty.NONE, com.mojang.serialization.Lifecycle.stable()));
        server.players = BridgePlayerList.create(bridge, server, folder);
        set(server, "playerList", server.players);
        server.scoreboard = new net.minecraft.server.ServerScoreboard(server);
        server.folder = folder;
        current = server;
        set(server, "fixerUpper", DataFixers.getDataFixer());
        // A server's settings: Minecraft's defaults, as there is no such file.
        try {
            Field settings = net.minecraft.server.dedicated.DedicatedServer.class.getDeclaredField("settings");
            settings.setAccessible(true);
            settings.set(server, new net.minecraft.server.dedicated.DedicatedServerSettings(folder.resolve("server.properties")));
        } catch (RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: no server settings, a mod's code failed as they were read: " + e);
        }
        loadServerConfigs(folder); // mods read them as a level is made
        set(server, "worldGenSettings", new net.minecraft.world.level.levelgen.WorldGenSettings(
                new net.minecraft.world.level.levelgen.WorldOptions(0L, true, false), BridgeLevel.flat()));
        Allocate.fill(server, folder.toFile());
        try {
            set(server, "perWorldTickTimes", new java.util.IdentityHashMap<>()); // NeoForge's, what mods show of a level's speed
        } catch (NoSuchFieldException absent) {
            // Fabric, or a version without it.
        }
        try {
            set(server, "profiler", net.minecraft.util.profiling.InactiveProfiler.INSTANCE); // what mods time their work with
        } catch (NoSuchFieldException absent) {
            // A version whose profiler is asked for elsewhere.
        }
        sided("setServer", server);
        Object stem = stem(server, resources);
        BridgeLevel overworld = BridgeLevel.create(bridge, server);
        levels.put(Level.OVERWORLD, overworld);
        Field levelServer = ServerLevel.class.getDeclaredField("server");
        levelServer.setAccessible(true);
        levelServer.set(overworld, server);
        // What mods added to the making of a server and of its levels, as neither is made as Minecraft makes them.
        for (Class<?> c = DedicatedServer.class; c != Object.class; c = c.getSuperclass()) {
            BridgeMixins.run(server, c, "<init>", Thread.currentThread(), java.net.Proxy.NO_PROXY, DataFixers.getDataFixer(), stem);
        }
        BridgeMixins.run(server, MinecraftServer.class, "createLevels");
        return server;
    }

    interface Work {
        void run() throws ReflectiveOperationException;
    }

    /** Does this while a server with every registry and nothing else is the running one: Fabric API as a NeoForge mod asks that. */
    static void withStandIn(Work work) throws ReflectiveOperationException {
        BridgeServer server = Allocate.instance(BridgeServer.class);
        server.registries = HorizonExport.withDimensions();
        Field running = null;
        for (String name : new String[] {"net.neoforged.neoforge.server.ServerLifecycleHooks", "net.minecraftforge.server.ServerLifecycleHooks"}) {
            try {
                running = Class.forName(name).getDeclaredField("currentServer");
                running.setAccessible(true);
            } catch (ClassNotFoundException absent) {
                // Fabric, or the other loader's.
            }
        }
        Object before = running == null ? null : running.get(null);
        try {
            if (running != null) {
                running.set(null, server);
            }
            work.run();
        } finally {
            if (running != null) {
                running.set(null, before);
            }
        }
    }

    /** Makes what a world is started from: mods' mixins take its registries, data and settings as it is made. */
    private static Object stem(BridgeServer server, Object resources) {
        try {
            var layers = net.minecraft.server.RegistryLayer.createRegistryAccess();
            var fixed = layers.compositeAccess();
            var all = layers.replaceFrom(net.minecraft.server.RegistryLayer.WORLD, new net.minecraft.core.RegistryAccess.ImmutableRegistryAccess(
                            java.util.stream.Stream.<net.minecraft.core.Registry<?>>concat(server.registryAccess().registries()
                                    .filter(entry -> fixed.registries().noneMatch(f -> f.key() == entry.key())).map(entry -> entry.value()),
                                    java.util.stream.Stream.of(HorizonExport.levelStems())).toList()).freeze());
            set(server, "registries", all);
            java.util.List<Object> parts = new java.util.ArrayList<>(java.util.List.of(server.getWorldData(), all));
            for (Class<?> c = server.getClass(); c != null; c = c.getSuperclass()) {
                addFields(server, c, parts);
            }
            if (resources != null) {
                addFields(resources, resources.getClass(), parts);
            }
            return made(Class.forName("net.minecraft.server.WorldStem"), parts);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: a mod's code failed as the world's stem was made: " + (e.getCause() == null ? e : e.getCause()));
            return null;
        }
    }

    private static void addFields(Object from, Class<?> declared, java.util.List<Object> parts) throws ReflectiveOperationException {
        for (Field field : declared.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) {
                field.setAccessible(true);
                Object value = field.get(from);
                if (value != null) {
                    parts.add(value);
                }
            }
        }
    }

    /** A record of these parts, each found by its type. */
    private static Object made(Class<?> record, java.util.List<Object> parts) throws ReflectiveOperationException {
        var constructor = record.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        Object[] values = new Object[constructor.getParameterCount()];
        for (int i = 0; i < values.length; i++) {
            Class<?> type = constructor.getParameterTypes()[i];
            Object part = parts.stream().filter(type::isInstance).findFirst().orElse(null);
            values[i] = part == null && type.isRecord() ? made(type, parts) : part;
        }
        return constructor.newInstance(values);
    }

    /** Tells Forge's and NeoForge's {@code LogicalSidedProvider} (whose queue a mod's work goes on) of a side. */
    static void sided(String setter, Object side) {
        for (String name : new String[] {"net.neoforged.neoforge.common.util.LogicalSidedProvider", "net.minecraftforge.common.util.LogicalSidedProvider",
                "net.minecraftforge.fml.LogicalSidedProvider"}) {
            try {
                Class.forName(name).getMethod(setter, java.util.function.Supplier.class).invoke(null, (java.util.function.Supplier<Object>) () -> side);
            } catch (ReflectiveOperationException | LinkageError absent) {
                // The other loader's, or another version's.
            }
        }
    }

    /** This thread is the server's from now on: mods check that they are on it. */
    static void runs(BridgeServer server) {
        try {
            set(server, "serverThread", Thread.currentThread());
        } catch (ReflectiveOperationException e) {
            System.err.println("Copperbrew: the server's thread is not known to mods: " + e);
        }
    }

    private static volatile BridgeServer current;

    /** The bridge's server, once made. */
    static BridgeServer current() {
        return current;
    }

    /** The bridge's data folder: Copperbrew's own, then the open world's copperbrew/. */
    private Path folder;

    private net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager templates;
    private net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess levelStorage;

    /**
     * A world folder of the bridge's own, for what Minecraft's code keeps in files. Minecraft locks
     * one for one process: world generation helpers each have their own.
     */
    synchronized net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess levelStorage() throws java.io.IOException {
        if (levelStorage == null) {
            Path base = Bridge.HELPER
                    ? folder.resolve("structures-helpers").resolve(RUN)
                    : folder.resolve("structures");
            Files.createDirectories(base);
            try {
                levelStorage = net.minecraft.world.level.storage.LevelStorageSource.createDefault(base).createAccess("world");
            } catch (java.io.IOException e) {
                throw e;
            } catch (Exception e) {
                throw new java.io.IOException(e);
            }
        }
        return levelStorage;
    }

    /**
     * The structure templates (the {@code .nbt} pieces in the mods' and Minecraft's data, and the
     * ones the world saved), as a server keeps them; made on first use. The world's saved ones are
     * kept in the bridge's folder ({@code <world>/copperbrew/structures/generated}).
     */
    @Override
    public synchronized net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager getStructureTemplateManager() {
        if (templates == null) {
            try {
                // Helpers read the mods' templates; the world's saved ones are the main process's.
                templates = new net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager(
                        new BridgeResources("data"), levelStorage(), DataFixers.getDataFixer(),
                        net.minecraft.core.registries.BuiltInRegistries.BLOCK);
            } catch (Exception e) {
                throw new IllegalStateException("structure templates not set up: " + e, e);
            }
        }
        return templates;
    }

    // The two settings a level's constructor asks for: as a server's defaults, without the file's.
    @Override
    public int getMaxChainedNeighborUpdates() {
        return 1000000;
    }

    @Override
    public boolean forceSynchronousWrites() {
        return false;
    }

    private static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        Field f = MinecraftServer.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    /** Writes the saved data that changed, as the server does when it saves the world. */
    void save() {
        if (Bridge.HELPER) {
            return; // A helper's data is the main process's to keep.
        }
        storage.scheduleSave().join();
        for (SavedDataStorage other : dimensionStorage().values()) {
            other.scheduleSave().join();
        }
    }

    /**
     * Each dimension's own saved data, as each of vanilla's levels keeps its own: the Overworld's is
     * the server's; another's is in {@code dimensions/<namespace>/<path>/data}, as vanilla's folders are.
     */
    private Map<String, SavedDataStorage> dimensionStorage; // made on first use: allocated, not constructed

    private Map<String, SavedDataStorage> dimensionStorage() {
        if (dimensionStorage == null) {
            dimensionStorage = new java.util.HashMap<>();
        }
        return dimensionStorage;
    }

    SavedDataStorage storageOf(String dimension) {
        if (dimension == null || dimension.equals("minecraft:overworld") || folder == null) {
            return storage;
        }
        return dimensionStorage().computeIfAbsent(dimension, d -> {
            var id = net.minecraft.resources.Identifier.parse(d);
            Path data = folder.resolve("dimensions").resolve(id.getNamespace()).resolve(id.getPath()).resolve("data");
            try {
                Files.createDirectories(data);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return new SavedDataStorage(data, DataFixers.getDataFixer(), registries);
        });
    }

    /**
     * A world opened in Horizon: the mods' saved data now lives in its folder
     * ({@code <world>/copperbrew/data}), so it travels with the world and its backups.
     */
    private net.minecraft.util.debug.ServerDebugSubscribers debug;

    /** Who watches the game's debug views: nobody, on the bridge's server. */
    @Override
    public net.minecraft.util.debug.ServerDebugSubscribers debugSubscribers() {
        if (debug == null) {
            debug = new net.minecraft.util.debug.ServerDebugSubscribers(this);
        }
        return debug;
    }

    /**
     * Tells the mods the server has started, as a server does once its world is loaded: NeoForge's
     * {@code ServerAboutToStartEvent}, {@code ServerStartingEvent} and {@code ServerStartedEvent}, Fabric's {@code SERVER_STARTING} and
     * {@code SERVER_STARTED}. Mods build caches from the loaded recipes and data there (Tinkers'
     * smeltery fuels and casting recipes). Configs and the server's data are set up already.
     */
    void announceStarted() {
        boolean forge = false;
        try {
            Class<?> hooks = Class.forName("net.neoforged.neoforge.server.ServerLifecycleHooks");
            Field current = hooks.getDeclaredField("currentServer");
            current.setAccessible(true);
            current.set(null, this);
            forge = true;
            Object bus = Class.forName("net.neoforged.neoforge.common.NeoForge").getField("EVENT_BUS").get(null);
            var post = Class.forName("net.neoforged.bus.api.IEventBus").getMethod("post", Class.forName("net.neoforged.bus.api.Event"));
            // The tags are loaded (NeoForge's TagsUpdatedEvent, as ReloadableServerResources posts it
            // once the data's tags are bound): mods wait for it before using tag-driven data.
            try {
                Object resources = HorizonExport.serverResources();
                Object managers = resources == null ? null : resources.getClass().getMethod("managers").invoke(resources);
                Object event = Class.forName("net.neoforged.neoforge.event.TagsUpdatedEvent$ServerDataLoad")
                        .getConstructor(net.minecraft.server.ReloadableServerResources.class, net.minecraft.core.RegistryAccess.class)
                        .newInstance(managers, registryAccess());
                post.invoke(bus, event);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Throwable cause = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
                System.err.println("Copperbrew: TagsUpdatedEvent failed: " + cause);
            }
            for (String name : new String[] {"ServerAboutToStartEvent", "ServerStartingEvent", "ServerStartedEvent"}) {
                try {
                    Object event = Class.forName("net.neoforged.neoforge.event.server." + name)
                            .getConstructor(MinecraftServer.class).newInstance(this);
                    post.invoke(bus, event);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    Throwable cause = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
                    System.err.println("Copperbrew: " + name + " failed: " + cause);
                }
                if (name.equals("ServerAboutToStartEvent")) {
                    BridgeLives.levels("Load");
                }
            }
        } catch (ClassNotFoundException notNeoForge) {
            // Fabric's below.
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the server's start not announced to NeoForge mods: " + e);
        }
        try {
            // Fabric's CommonLifecycleEvents.TAGS_LOADED, as the server fires it once tags are bound.
            Class<?> common = Class.forName("net.fabricmc.fabric.api.event.lifecycle.v1.CommonLifecycleEvents");
            Field field = common.getField("TAGS_LOADED");
            Class<?> callback = (Class<?>) ((java.lang.reflect.ParameterizedType) field.getGenericType()).getActualTypeArguments()[0];
            Object invoker = Class.forName("net.fabricmc.fabric.api.event.Event").getMethod("invoker").invoke(field.get(null));
            for (var m : callback.getMethods()) {
                if (m.getParameterCount() == 2 && m.getParameterTypes()[1] == boolean.class) {
                    m.invoke(invoker, registryAccess(), false);
                }
            }
        } catch (ClassNotFoundException notFabric) {
            // NeoForge's above.
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
            System.err.println("Copperbrew: Fabric's TAGS_LOADED failed: " + cause);
        }
        try {
            Class<?> events = Class.forName("net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents");
            for (String name : new String[] {"SERVER_STARTING", "SERVER_STARTED"}) {
                try {
                    Field field = events.getField(name);
                    Object event = field.get(null);
                    // The callback's own interface (Event<ServerStarting>), whose method is public.
                    Class<?> callback = (Class<?>) ((java.lang.reflect.ParameterizedType) field.getGenericType()).getActualTypeArguments()[0];
                    Object invoker = Class.forName("net.fabricmc.fabric.api.event.Event").getMethod("invoker").invoke(event);
                    for (var m : callback.getMethods()) {
                        if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == MinecraftServer.class) {
                            m.invoke(invoker, this);
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    Throwable cause = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
                    System.err.println("Copperbrew: Fabric's " + name + " failed: " + cause);
                }
                if (name.equals("SERVER_STARTING") && !forge) {
                    BridgeLives.levels("Load");
                }
            }
        } catch (ClassNotFoundException notFabric) {
            // NeoForge's above.
        }
    }

    /**
     * Tells the mods a player joined, as a server does once the player is in the world and their
     * client can hear: NeoForge's {@code OnDatapackSyncEvent} (mods send the client their data
     * there: Tinkers' materials and stats) and {@code PlayerLoggedInEvent}; Fabric's
     * {@code SYNC_DATA_PACK_CONTENTS} (joined) and {@code ServerPlayConnectionEvents.JOIN} is
     * not sent (it wants a packet sender).
     */
    void playerJoined(net.minecraft.server.level.ServerPlayer player) {
        try {
            Object bus = Class.forName("net.neoforged.neoforge.common.NeoForge").getField("EVENT_BUS").get(null);
            var post = Class.forName("net.neoforged.bus.api.IEventBus").getMethod("post", Class.forName("net.neoforged.bus.api.Event"));
            try {
                Object sync = Class.forName("net.neoforged.neoforge.event.OnDatapackSyncEvent")
                        .getConstructor(net.minecraft.server.players.PlayerList.class, net.minecraft.server.level.ServerPlayer.class)
                        .newInstance(getPlayerList(), player);
                post.invoke(bus, sync);
                // The recipe types the mods asked to send, sent as the server's player list does
                // after the event (the client posts RecipesReceivedEvent for them).
                Object types = sync.getClass().getMethod("getRecipeTypesToSend").invoke(sync);
                Class.forName("net.neoforged.neoforge.common.CommonHooks")
                        .getMethod("sendRecipes", net.minecraft.server.level.ServerPlayer.class, java.util.Set.class,
                                net.minecraft.world.item.crafting.RecipeMap.class)
                        .invoke(null, player, types, getRecipeManager().getClass().getMethod("recipeMap").invoke(getRecipeManager()));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Throwable cause = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
                System.err.println("Copperbrew: OnDatapackSyncEvent failed: " + cause);
            }
            try {
                post.invoke(bus, Class.forName("net.neoforged.neoforge.event.entity.player.PlayerEvent$PlayerLoggedInEvent")
                        .getConstructor(net.minecraft.world.entity.player.Player.class).newInstance(player));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Throwable cause = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
                System.err.println("Copperbrew: PlayerLoggedInEvent failed: " + cause + " at " + (cause.getStackTrace().length > 0 ? cause.getStackTrace()[0] : null));
            }
        } catch (ClassNotFoundException notNeoForge) {
            // Fabric's below.
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: a player's joining not announced to NeoForge mods: " + e);
        }
        try {
            Class<?> events = Class.forName("net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents");
            Field field = events.getField("SYNC_DATA_PACK_CONTENTS");
            Class<?> callback = (Class<?>) ((java.lang.reflect.ParameterizedType) field.getGenericType()).getActualTypeArguments()[0];
            Object invoker = Class.forName("net.fabricmc.fabric.api.event.Event").getMethod("invoker").invoke(field.get(null));
            for (var m : callback.getMethods()) {
                if (m.getParameterCount() == 2 && m.getParameterTypes()[1] == boolean.class) {
                    m.invoke(invoker, player, true);
                }
            }
        } catch (ClassNotFoundException | NoSuchFieldException notFabric) {
            // NeoForge's above.
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
            System.err.println("Copperbrew: Fabric's SYNC_DATA_PACK_CONTENTS failed: " + cause);
        }
    }

    private net.minecraft.world.clock.ServerClockManager clocks;
    private net.minecraft.world.level.saveddata.WeatherData weather;

    /** The world's clocks, as Horizon's tick told them ({@link #clock}). */
    @Override
    public synchronized net.minecraft.world.clock.ServerClockManager clockManager() {
        if (clocks == null) {
            try {
                var made = net.minecraft.world.clock.ServerClockManager.class
                        .getDeclaredConstructor(net.minecraft.world.clock.PackedClockStates.class);
                made.setAccessible(true);
                clocks = made.newInstance(net.minecraft.world.clock.PackedClockStates.EMPTY);
                clocks.init(this);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("the world's clocks not made: " + e, e);
            }
        }
        return clocks;
    }

    // shortcut: a time or weather a mod sets lasts until the next tick, send it to Horizon when a mod needs it
    void clock(net.minecraft.core.Holder<net.minecraft.world.clock.WorldClock> clock, long ticks) {
        clockManager().getInstance(clock).loadFrom(new net.minecraft.world.clock.ClockState(ticks, 0, 1, false));
    }

    @Override
    public synchronized net.minecraft.world.level.saveddata.WeatherData getWeatherData() {
        if (weather == null) {
            weather = new net.minecraft.world.level.saveddata.WeatherData();
        }
        return weather;
    }

    void weather(boolean raining, boolean thundering) {
        getWeatherData().setRaining(raining);
        getWeatherData().setThundering(thundering);
    }

    /** The world's rules, as Horizon sent them (kept on the Overworld's level). */
    @Override
    public net.minecraft.world.level.gamerules.GameRules getGameRules() {
        ServerLevel overworld = overworld();
        return overworld == null ? null : overworld.getGameRules();
    }

    void openWorld(Path folder) throws Exception {
        save();
        dimensionStorage().clear();
        Path data = folder.resolve("data");
        Files.createDirectories(data);
        storage = new SavedDataStorage(data, DataFixers.getDataFixer(), registries);
        set(this, "savedDataStorage", storage);
        sequences = null;
        this.folder = folder;
        templates = null;
        if (levelStorage != null) {
            levelStorage.close();
            levelStorage = null;
        }
        openStorage(folder);
        loadServerConfigs(folder);
    }

    /**
     * The save folder mods ask the server for ({@code getWorldPath}): the bridge's folder in the
     * world, not the world itself, whose files and lock are Horizon's.
     */
    private void openStorage(Path folder) throws java.io.IOException, ReflectiveOperationException {
        if (storageSource != null) {
            storageSource.close();
        }
        // Each helper has a folder of its own, as only one process may hold one.
        Path own = Bridge.HELPER
                ? folder.resolve("structures-helpers").resolve(RUN + "-world") : folder.toAbsolutePath();
        set(this, "storageSource", net.minecraft.world.level.storage.LevelStorageSource.createDefault(own.getParent())
                .createAccess(own.getFileName().toString()));
    }

    /**
     * On NeoForge, the world's own settings files ({@code serverconfig}: NeoForge's and every
     * mod's), which a server loads as a world opens; the mods' code reads them (a mob's climbing
     * reads NeoForge's). Values not in the files are their defaults.
     */
    static void loadServerConfigs(Path folder) {
        try {
            Class<?> tracker = Class.forName("net.neoforged.fml.config.ConfigTracker");
            Class<?> type = Class.forName("net.neoforged.fml.config.ModConfig$Type");
            Object instance = tracker.getField("INSTANCE").get(null);
            // Called SERVER in older NeoForge, SYNCED (sent to players as they join) since.
            Object server = null;
            for (Object constant : type.getEnumConstants()) {
                String name = ((Enum<?>) constant).name();
                if (name.equals("SERVER") || name.equals("SYNCED")) {
                    server = constant;
                }
            }
            if (server == null) {
                return;
            }
            tracker.getMethod("unloadConfigs", type).invoke(instance, server);
            Path configs = folder.resolve("serverconfig");
            Files.createDirectories(configs);
            tracker.getMethod("loadConfigs", type, Path.class).invoke(instance, server, configs);
        } catch (ClassNotFoundException notNeoForge) {
            // Fabric keeps no such settings.
        } catch (ReflectiveOperationException | java.io.IOException e) {
            System.err.println("Copperbrew: the world's settings files were not loaded: " + e);
        }
    }

    /**
     * The random sequences loot tables draw from, as a server keeps them (seeded from 0: Horizon's
     * world seed is not passed to the bridge yet).
     */
    @Override
    public net.minecraft.util.RandomSource getRandomSequence(net.minecraft.resources.Identifier id) {
        if (sequences == null) {
            sequences = new net.minecraft.world.RandomSequences();
        }
        return sequences.get(id, 0L);
    }

    private net.minecraft.world.RandomSequences sequences;

    @Override
    public net.minecraft.server.ReloadableServerRegistries.Holder reloadableRegistries() {
        return HorizonExport.lootRegistries();
    }

    @Override
    public net.minecraft.server.ServerScoreboard getScoreboard() {
        return scoreboard;
    }

    @Override
    public BridgePlayerList getPlayerList() {
        return players;
    }

    @Override
    public SavedDataStorage getDataStorage() {
        return storage;
    }

    @Override
    public RegistryAccess.Frozen registryAccess() {
        return registries;
    }

    @Override
    public ServerLevel getLevel(ResourceKey<Level> dimension) {
        ServerLevel here = overworld();
        if (here == null || dimension.equals(here.dimension())) {
            return here;
        }
        String id = dimension.identifier().toString();
        boolean known = id.equals("minecraft:overworld") || id.equals("minecraft:the_nether") || id.equals("minecraft:the_end")
                || BridgeDimensions.isModDimension(id);
        // Another dimension: its own stand-in world, whose questions are about that dimension.
        return known && here instanceof BridgeLevel level ? BridgeLevel.other(level.bridge(), id) : null;
    }

    // Horizon decides game modes; a stand-in player's comes with each call.
    @Override
    public net.minecraft.world.level.GameType getForcedGameType() {
        return null;
    }

    @Override
    public boolean forceGameMode() {
        return false;
    }

    @Override
    public net.minecraft.world.level.GameType getDefaultGameType() {
        return net.minecraft.world.level.GameType.SURVIVAL;
    }

    @Override
    public net.minecraft.server.permissions.LevelBasedPermissionSet getProfilePermissions(net.minecraft.server.players.NameAndId who) {
        return net.minecraft.server.permissions.LevelBasedPermissionSet.ALL;
    }

    /** The world's spawn, as Horizon last named it. */
    static volatile net.minecraft.world.level.storage.LevelData.RespawnData spawn =
            net.minecraft.world.level.storage.LevelData.RespawnData.DEFAULT;

    @Override
    public net.minecraft.world.level.storage.LevelData.RespawnData getRespawnData() {
        return spawn;
    }

    /** Horizon guards its spawn itself. */
    @Override
    public boolean isUnderSpawnProtection(ServerLevel level, net.minecraft.core.BlockPos pos, net.minecraft.world.entity.player.Player player) {
        return false;
    }

    @Override
    public boolean isDedicatedServer() {
        return false;
    }

    /** Work a mod hands the server thread: the bridge is on it already, so it runs now. */
    @Override
    public void execute(Runnable task) {
        task.run();
    }

    @Override
    public boolean isSameThread() {
        return true;
    }
}
