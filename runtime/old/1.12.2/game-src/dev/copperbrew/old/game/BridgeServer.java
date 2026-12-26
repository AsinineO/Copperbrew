package dev.copperbrew.old.game;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.minecraft.MinecraftSessionService;
import com.mojang.authlib.yggdrasil.YggdrasilAuthenticationService;
import java.io.File;
import java.io.IOException;
import java.net.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.integrated.IntegratedPlayerList;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.server.management.PlayerProfileCache;
import net.minecraft.world.DimensionType;
import net.minecraft.world.GameType;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;
import net.minecraft.world.chunk.storage.AnvilSaveHandler;
import net.minecraft.world.storage.WorldInfo;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.FMLCommonHandler;

/** The server the mods find themselves on: Minecraft's own, made as the client makes it for a world of its own, with worlds that are Horizon's. */
final class BridgeServer extends IntegratedServer {
    static BridgeServer current;
    private AnvilSaveHandler saves;
    private WorldInfo info;
    private static final Map<UUID, BridgePlayer> PLAYERS = new LinkedHashMap<>();

    private BridgeServer(Minecraft minecraft, File folder, WorldSettings settings, YggdrasilAuthenticationService accounts, MinecraftSessionService sessions) {
        super(minecraft, folder.getName(), "Copperbrew", settings, accounts, sessions, accounts.createProfileRepository(),
                new PlayerProfileCache(accounts.createProfileRepository(), new File(folder, "usercache.json")));
        // Stands for other engines' blocks too: mods ask whether a block can have a tile entity before they ask for it (Storages).
        net.minecraft.init.Blocks.BEDROCK.isTileProvider = true;
    }

    /** Opens a world with the mods' data in {@code folder}, closing the one before; the calling thread is the server's. */
    static void open(File folder) throws IOException {
        if (current != null) {
            close();
        }
        Generation.clear();
        folder.mkdirs();
        Minecraft minecraft = Minecraft.getMinecraft();
        WorldSettings settings = new WorldSettings(0L, GameType.SURVIVAL, true, false, WorldType.DEFAULT);
        settings.enableCommands();
        YggdrasilAuthenticationService accounts = new YggdrasilAuthenticationService(Proxy.NO_PROXY, UUID.randomUUID().toString());
        BridgeServer server = new BridgeServer(minecraft, folder, settings, accounts, accounts.createMinecraftSessionService());
        server.serverThread = Thread.currentThread();
        server.setServerOwner("Player");
        server.setOnlineMode(false);
        server.setCanSpawnAnimals(true);
        server.setCanSpawnNPCs(true);
        server.setAllowPvp(true);
        minecraft.integratedServer = server;
        minecraft.integratedServerIsRunning = true;
        FMLCommonHandler forge = FMLCommonHandler.instance();
        forge.handleServerAboutToStart(server);
        server.setPlayerList(new Players(server));
        server.saves = new AnvilSaveHandler(folder.getAbsoluteFile().getParentFile(), folder.getName(), true, server.getDataFixer());
        server.info = new WorldInfo(settings, folder.getName());
        current = server;
        server.load(0).initialize(settings);
        for (int dimension : DimensionManager.getStaticDimensionIDs()) {
            if (!DIMENSIONS.containsValue(dimension)) {
                DIMENSIONS.put(Dimensions.name(dimension), dimension);
            }
        }
        Numbers.open(server.saves.getWorldDirectory(), DIMENSIONS, number -> DimensionManager.registerDimension(number, DimensionType.OVERWORLD));
        for (int dimension : DimensionManager.getStaticDimensionIDs()) {
            if (dimension != 0) {
                server.load(dimension);
            }
        }
        server.getPlayerList().setPlayerManager(new WorldServer[] {world(0)});
        for (WorldServer world : DimensionManager.getWorlds()) {
            MinecraftForge.EVENT_BUS.post(new WorldEvent.Load(world));
        }
        server.serverRunning = true;
        forge.handleServerStarting(server);
        forge.handleServerStarted();
    }

    private BridgeWorld load(int dimension) throws IOException {
        BridgeWorld world = new BridgeWorld(this, saves, info, dimension, profiler);
        world.readTiles(new File(saves.getWorldDirectory(), "tiles" + dimension + ".dat"));
        return world;
    }

    private static void close() throws IOException {
        current.save();
        Client.leave();
        FMLCommonHandler.instance().handleServerStopping();
        PLAYERS.clear();
        current.serverRunning = false;
        for (WorldServer world : DimensionManager.getWorlds()) {
            MinecraftForge.EVENT_BUS.post(new WorldEvent.Unload(world));
            DimensionManager.setWorld(world.provider.getDimension(), null, current);
        }
        FMLCommonHandler.instance().handleServerStopped();
        Creatures.clear();
        Numbers.close(DIMENSIONS);
        current = null;
    }

    void save() throws IOException {
        for (WorldServer world : DimensionManager.getWorlds()) {
            ((BridgeWorld) world).writeTiles(new File(saves.getWorldDirectory(), "tiles" + world.provider.getDimension() + ".dat"));
            world.mapStorage.saveAllData();
            world.perWorldStorage.saveAllData();
        }
        PLAYERS.values().forEach(player -> getPlayerList().writePlayerData(player));
    }

    static BridgeWorld world(int dimension) {
        return (BridgeWorld) DimensionManager.getWorld(dimension);
    }

    private static final Map<String, Integer> DIMENSIONS = new LinkedHashMap<>(Map.of("minecraft:overworld", 0, "minecraft:the_nether", -1, "minecraft:the_end", 1));

    /** The world for one of Horizon's dimensions; one this game has not is another of the surface's kind to its mods. */
    static BridgeWorld world(String name) {
        int id = DIMENSIONS.computeIfAbsent(name, n -> Numbers.give(n, number -> DimensionManager.registerDimension(number, DimensionType.OVERWORLD)));
        BridgeWorld world = world(id);
        if (world == null) {
            try {
                world = current.load(id);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            MinecraftForge.EVENT_BUS.post(new WorldEvent.Load(world));
        }
        return world;
    }

    static int number(BridgeWorld world) {
        return world.provider.getDimension();
    }

    static String name(int dimension) {
        return DIMENSIONS.entrySet().stream().filter(e -> e.getValue() == dimension).map(Map.Entry::getKey).findFirst().orElse("copperbrew:dimension" + dimension);
    }

    // --- players ---

    static List<BridgePlayer> players() {
        return new ArrayList<>(PLAYERS.values());
    }

    /** Horizon's player as this game has them; the first is the one its client plays. */
    static BridgePlayer player(UUID uuid, String name, BridgeWorld world) {
        BridgePlayer player = PLAYERS.get(uuid);
        if (player == null) {
            GameProfile profile = new GameProfile(uuid, name);
            if (PLAYERS.isEmpty()) {
                Client.join(profile);
                player = (BridgePlayer) current.getPlayerList().getPlayerByUUID(uuid);
            } else {
                player = (BridgePlayer) current.getPlayerList().createPlayerForUser(profile);
                player.connection = new BridgePlayer.Deaf(current, player);
                current.getPlayerList().playerLoggedIn(player);
                FMLCommonHandler.instance().firePlayerLoggedIn(player);
            }
            PLAYERS.put(uuid, player);
        }
        if (player.world != world) {
            player.moveTo(world);
        }
        return player;
    }

    /** What the sides sent each other arrives, and what the mods left for the next tick is done. */
    static void settle() {
        if (current == null) {
            return;
        }
        for (int rounds = 0; rounds < 20; rounds++) { // answers to answers
            current.getNetworkSystem().networkTick();
            Client.quiet();
            boolean any = false;
            while (true) {
                FutureTask<?> task;
                synchronized (current.futureTaskQueue) {
                    task = current.futureTaskQueue.poll();
                }
                if (task == null) {
                    break;
                }
                any = true;
                task.run();
                try {
                    task.get();
                } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
                    Bridge.problem(e.getCause() != null ? e.getCause() : e);
                }
            }
            Client.quiet();
            if (!Client.settle() && !any) {
                break;
            }
        }
        for (WorldServer world : DimensionManager.getWorlds()) {
            world.playerChunkMap.tick();
            ((BridgeWorld) world).sendVanilla();
        }
        Storages.flush();
    }

    @Override
    public boolean isCallingFromMinecraftThread() {
        return Thread.currentThread() == Sides.server;
    }

    private static final class Players extends IntegratedPlayerList {
        Players(BridgeServer server) {
            super(server);
        }

        @Override
        public EntityPlayerMP createPlayerForUser(GameProfile profile) {
            return new BridgePlayer(current, world(0), profile);
        }

        @Override
        public String allowUserToConnect(java.net.SocketAddress address, GameProfile profile) {
            return null;
        }

        @Override
        public void transferPlayerToDimension(EntityPlayerMP player, int dimension, net.minecraft.world.Teleporter how) {
            player.changeDimension(dimension, how);
        }

        @Override
        public void transferPlayerToDimension(EntityPlayerMP player, int dimension, net.minecraftforge.common.util.ITeleporter how) {
            player.changeDimension(dimension, how);
        }

        /** Of two kinds of names only: Horizon says who joined. */
        @Override
        public void sendMessage(net.minecraft.util.text.ITextComponent text, boolean system) {
            if (!(text instanceof net.minecraft.util.text.TextComponentTranslation told && told.getKey().startsWith("multiplayer.player."))) {
                super.sendMessage(text, system);
            }
        }
    }
}
