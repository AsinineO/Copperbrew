package dev.copperbrew.old.game;

import com.mojang.authlib.GameProfile;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.integrated.IntegratedPlayerList;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;
import net.minecraft.world.chunk.storage.AnvilSaveHandler;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.WorldEvent;
import cpw.mods.fml.common.FMLCommonHandler;

/** The server the mods find themselves on: Minecraft's own, made as the client makes it for a world of its own, with worlds that are Horizon's. */
final class BridgeServer extends IntegratedServer {
    static BridgeServer current;
    private AnvilSaveHandler saves;
    private WorldSettings settings;
    private static final Map<UUID, BridgePlayer> PLAYERS = new LinkedHashMap<>();

    private BridgeServer(Minecraft minecraft, File folder, WorldSettings settings) {
        super(minecraft, folder.getName(), "Copperbrew", settings);
        // Stands for other engines' blocks too: mods ask whether a block can have a tile entity before they ask for it (Storages).
        net.minecraft.init.Blocks.bedrock.isTileProvider = true;
        this.settings = settings;
    }

    /** Opens a world with the mods' data in {@code folder}, closing the one before; the calling thread is the server's. */
    static void open(File folder) throws IOException {
        if (current != null) {
            close();
        }
        Generation.clear();
        folder.mkdirs();
        Minecraft minecraft = Minecraft.getMinecraft();
        WorldSettings settings = new WorldSettings(0L, net.minecraft.world.WorldSettings.GameType.SURVIVAL, true, false, WorldType.DEFAULT);
        settings.enableCommands();
        BridgeServer server = new BridgeServer(minecraft, folder, settings);
        server.setServerOwner("Player");
        server.setOnlineMode(false);
        server.setCanSpawnAnimals(true);
        server.setCanSpawnNPCs(true);
        server.setAllowPvp(true);
        minecraft.theIntegratedServer = server;
        minecraft.integratedServerIsRunning = true;
        FMLCommonHandler forge = FMLCommonHandler.instance();
        forge.handleServerAboutToStart(server);
        server.setConfigManager(new Players(server));
        server.saves = new AnvilSaveHandler(folder.getAbsoluteFile().getParentFile(), folder.getName(), true);
        current = server;
        server.load(0);
        for (int dimension : DimensionManager.getStaticDimensionIDs()) {
            if (!DIMENSIONS.containsValue(dimension)) {
                DIMENSIONS.put(Dimensions.name(dimension), dimension);
            }
        }
        Numbers.open(server.saves.getWorldDirectory(), DIMENSIONS, number -> DimensionManager.registerDimension(number, 0));
        for (int dimension : DimensionManager.getStaticDimensionIDs()) {
            if (dimension != 0) {
                server.load(dimension);
            }
        }
        server.getConfigurationManager().setPlayerManager(new WorldServer[] {world(0)});
        for (WorldServer world : DimensionManager.getWorlds()) {
            MinecraftForge.EVENT_BUS.post(new WorldEvent.Load(world));
        }
        server.serverRunning = true;
        forge.handleServerStarting(server);
        forge.handleServerStarted();
    }

    private BridgeWorld load(int dimension) throws IOException {
        BridgeWorld world = new BridgeWorld(this, saves, settings, dimension, theProfiler);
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
            DimensionManager.setWorld(world.provider.dimensionId, null);
        }
        FMLCommonHandler.instance().handleServerStopped();
        Creatures.clear();
        Numbers.close(DIMENSIONS);
        current = null;
    }

    void save() throws IOException {
        for (WorldServer world : DimensionManager.getWorlds()) {
            ((BridgeWorld) world).writeTiles(new File(saves.getWorldDirectory(), "tiles" + world.provider.dimensionId + ".dat"));
            world.mapStorage.saveAllData();
            world.perWorldStorage.saveAllData();
        }
        PLAYERS.values().forEach(player -> getConfigurationManager().writePlayerData(player));
    }

    static List<BridgeWorld> worlds() {
        List<BridgeWorld> out = new ArrayList<>();
        for (WorldServer world : DimensionManager.getWorlds()) {
            out.add((BridgeWorld) world);
        }
        return out;
    }

    static BridgeWorld world(int dimension) {
        return (BridgeWorld) DimensionManager.getWorld(dimension);
    }

    private static final Map<String, Integer> DIMENSIONS = new LinkedHashMap<>(Map.of("minecraft:overworld", 0, "minecraft:the_nether", -1, "minecraft:the_end", 1));

    /** The world for one of Horizon's dimensions; one this game has not is another of the surface's kind to its mods. */
    static BridgeWorld world(String name) {
        int id = DIMENSIONS.computeIfAbsent(name, n -> Numbers.give(n, number -> DimensionManager.registerDimension(number, 0)));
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
        return world.provider.dimensionId;
    }

    static String name(int dimension) {
        return DIMENSIONS.entrySet().stream().filter(e -> e.getValue() == dimension).map(Map.Entry::getKey).findFirst().orElseGet(() -> {
            DIMENSIONS.put("copperbrew:dimension" + dimension, dimension);
            return "copperbrew:dimension" + dimension;
        });
    }

    // --- players ---

    static List<BridgePlayer> players() {
        return new ArrayList<>(PLAYERS.values());
    }

    /** The player with this id who has joined, or null. */
    static BridgePlayer joined(UUID uuid) {
        for (Object one : current.getConfigurationManager().playerEntityList) {
            if (((BridgePlayer) one).getUniqueID().equals(uuid)) {
                return (BridgePlayer) one;
            }
        }
        return null;
    }

    /** Horizon's player as this game has them; the first is the one its client plays. */
    static BridgePlayer player(UUID uuid, String name, BridgeWorld world) {
        BridgePlayer player = PLAYERS.get(uuid);
        if (player == null) {
            GameProfile profile = new GameProfile(uuid, name);
            if (PLAYERS.isEmpty()) {
                Client.join(profile);
                player = joined(uuid);
            } else {
                player = (BridgePlayer) current.getConfigurationManager().createPlayerForUser(profile);
                player.playerNetServerHandler = new BridgePlayer.Deaf(current, player);
                current.getConfigurationManager().playerLoggedIn(player);
                FMLCommonHandler.instance().firePlayerLoggedIn(player);
            }
            PLAYERS.put(uuid, player);
        }
        if (player.worldObj != world) {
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
            if (!Client.settle()) {
                break;
            }
        }
        for (WorldServer world : DimensionManager.getWorlds()) {
            world.getPlayerManager().updatePlayerInstances();
            ((BridgeWorld) world).sendVanilla();
        }
        Storages.flush();
    }

    /** Where a mod asks for a dimension that is not loaded. */
    @Override
    public WorldServer worldServerForDimension(int dimension) {
        BridgeWorld world = world(dimension);
        return world != null ? world : DimensionManager.isDimensionRegistered(dimension) ? world(name(dimension)) : world(0);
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
            ((BridgePlayer) player).travel(dimension, how);
        }

        /** Not who joined: Horizon says so. */
        @Override
        public void sendChatMsgImpl(net.minecraft.util.IChatComponent text, boolean system) {
            if (!(text instanceof net.minecraft.util.ChatComponentTranslation told && told.getKey().startsWith("multiplayer.player."))) {
                super.sendChatMsgImpl(text, system);
            }
        }
    }
}
