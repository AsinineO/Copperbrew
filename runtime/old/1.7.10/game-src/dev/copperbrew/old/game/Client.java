package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiDownloadTerrain;
import net.minecraft.client.gui.GuiGameOver;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.multiplayer.ChunkProviderClient;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.network.NetHandlerLoginClient;
import net.minecraft.client.renderer.RenderBlocks;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.entity.Entity;
import net.minecraft.network.EnumConnectionState;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.handshake.client.C00Handshake;
import net.minecraft.network.login.client.C00PacketLoginStart;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.ChunkPosition;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.client.event.sound.PlaySoundEvent17;
import net.minecraftforge.common.MinecraftForge;

/** The first player's own game: a real client joined to {@link BridgeServer}, in a window nobody sees, whose screens and drawing go to Horizon. */
public final class Client {
    private static Minecraft minecraft;
    private static io.netty.channel.Channel serverEnd;

    private Client() {
    }

    // --- joining ---

    static void install(Minecraft minecraft) throws ReflectiveOperationException {
        Client.minecraft = minecraft;
        Drawing.check();
        Pictures.install(minecraft);
        minecraft.gameSettings.fancyGraphics = false; // no shadows under creatures: Horizon has its own
        minecraft.gameSettings.guiScale = 1;
        minecraft.gameSettings.renderDistanceChunks = 2;
        minecraft.gameSettings.pauseOnLostFocus = false;
        minecraft.mouseHelper = new net.minecraft.util.MouseHelper() {
            @Override
            public void grabMouseCursor() {
            }

            @Override
            public void ungrabMouseCursor() {
            }
        };
        minecraft.currentScreen = null; // the title screen: Horizon has its own
        Client ears = new Client();
        MinecraftForge.EVENT_BUS.register(ears);
    }

    /** The client's end of the connection; Minecraft forgets its own whenever a world loads. */
    private static NetworkManager link;

    /** The first player joins, as over a network: every message of the mods goes the way it would. The calling thread is the server's. */
    static void join(GameProfile profile) {
        SocketAddress address = BridgeServer.current.getNetworkSystem().addLocalEndpoint();
        Sides.onClient(() -> {
            minecraft.session = new net.minecraft.util.Session(profile.getName(), profile.getId().toString().replace("-", ""), "", "legacy");
            cpw.mods.fml.client.FMLClientHandler.instance().connectToRealmsServer("", 0); // connects nowhere: only readies Forge for a login
            // Forge gives this thread 5 seconds, but it waits while the server's lets the player in, which mods can make longer.
            java.lang.reflect.Field handler = cpw.mods.fml.client.FMLClientHandler.class.getDeclaredField("playClientBlock");
            handler.setAccessible(true);
            handler.set(cpw.mods.fml.client.FMLClientHandler.instance(), new java.util.concurrent.CountDownLatch(1) {
                @Override
                public boolean await(long time, java.util.concurrent.TimeUnit unit) throws InterruptedException {
                    return super.await(60, java.util.concurrent.TimeUnit.SECONDS);
                }
            });
            NetworkManager manager = NetworkManager.provideLocalClient(address);
            manager.setNetHandler(new NetHandlerLoginClient(manager, minecraft, null));
            manager.scheduleOutboundPacket(new C00Handshake(5, address.toString(), 0, EnumConnectionState.LOGIN));
            manager.scheduleOutboundPacket(new C00PacketLoginStart(profile));
            minecraft.myNetworkManager = link = manager;
            return null;
        });
        long until = System.nanoTime() + 60_000_000_000L;
        while (true) {
            BridgeServer.settle();
            BridgePlayer there = BridgeServer.joined(profile.getId());
            if (there != null && there.playerNetServerHandler != null && minecraft.thePlayer != null && minecraft.theWorld != null) {
                there.playerNetServerHandler = new BridgePlayer.Connection(BridgeServer.current, there.playerNetServerHandler.netManager, there);
                BridgeServer.settle();
                return;
            }
            if (System.nanoTime() > until || !link.isChannelOpen()) {
                throw new IllegalStateException("the player did not join: " + link.getExitMessage());
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static void leave() {
        Sides.onClient(() -> {
            if (link != null) {
                link.closeChannel(new net.minecraft.util.ChatComponentText("closed"));
                minecraft.myNetworkManager = link = null;
            }
            minecraft.theIntegratedServer = null; // or it would wait for that to stop itself
            try {
                minecraft.loadWorld(null);
            } catch (RuntimeException | LinkageError e) { // a mod's loading screen, which has nothing to show here
                System.err.println("Copperbrew: a mod failed as the world was left: " + e);
            }
            minecraft.theIntegratedServer = BridgeServer.current;
            minecraft.currentScreen = null;
            DRAWN.clear();
            Mirrors.clear();
            return null;
        });
        BridgeServer.current.getNetworkSystem().terminateEndpoints();
        serverEnd = null;
    }

    /** Waits until what either side has sent has reached the other's queue. */
    static void quiet() {
        NetworkManager manager = link;
        if (manager == null || minecraft.theWorld == null) { // during a login the network waits for the client
            return;
        }
        List<NetworkManager> ends = BridgeServer.current.getNetworkSystem().networkManagers;
        synchronized (ends) {
            serverEnd = ends.isEmpty() ? null : ends.get(ends.size() - 1).channel();
        }
        try {
            for (int i = 0; i < 2; i++) {
                for (io.netty.channel.Channel end : new io.netty.channel.Channel[] {manager.channel(), serverEnd}) {
                    if (end != null) {
                        end.eventLoop().submit(() -> { }).sync();
                    }
                }
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** What has come for the client is done; whether there was anything, for either side. */
    static boolean settle() {
        NetworkManager manager = link;
        if (manager == null) {
            return false;
        }
        boolean there = false;
        List<NetworkManager> ends = BridgeServer.current.getNetworkSystem().networkManagers;
        synchronized (ends) {
            for (NetworkManager end : ends) {
                there |= !end.receivedPacketsQueue.isEmpty();
            }
        }
        if (manager.receivedPacketsQueue.isEmpty() && minecraft.scheduledTasks.isEmpty() && minecraft.theWorld != null) {
            return there;
        }
        return Sides.onClient(() -> {
            boolean any = !manager.receivedPacketsQueue.isEmpty();
            Object before = minecraft.theWorld;
            try {
                manager.processReceivedPackets();
            } catch (RuntimeException | LinkageError e) {
                Bridge.problem(e);
            }
            while (true) {
                FutureTask<?> task;
                synchronized (minecraft.scheduledTasks) {
                    task = (FutureTask<?>) minecraft.scheduledTasks.poll();
                }
                if (task == null) {
                    break;
                }
                any = true;
                task.run();
                try {
                    task.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    Bridge.problem(e.getCause());
                }
            }
            // The loading screen, or what a mod shows instead: the game closes it once the player has a place.
            if (minecraft.currentScreen instanceof GuiDownloadTerrain || minecraft.theWorld != before && minecraft.currentScreen != null) {
                minecraft.displayGuiScreen(null);
            }
            return any;
        }) || there;
    }

    /** The client's new world takes its blocks from the server's, before anything is told of it. */
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void world(net.minecraftforge.event.world.WorldEvent.Load event) {
        if (event.world instanceof WorldClient world) {
            world.clientChunkProvider = new Chunks(world);
            world.chunkProvider = world.clientChunkProvider;
            world.worldAccesses.clear(); // the terrain's renderer: Horizon draws it
        }
    }

    private static BridgeWorld server() {
        return minecraft.theWorld == null ? null : BridgeServer.world(minecraft.theWorld.provider.dimensionId);
    }

    // --- the world as the client sees it ---

    private static final class Chunks extends ChunkProviderClient {
        private final Map<Long, Chunk> chunks = new HashMap<>();
        private final World world;

        Chunks(World world) {
            super(world);
            this.world = world;
        }

        @Override
        public Chunk provideChunk(int x, int z) {
            long key = net.minecraft.world.ChunkCoordIntPair.chunkXZ2Int(x, z) * 0x9E3779B97F4A7C15L;
            Chunk chunk = chunks.get(key);
            if (chunk == null) {
                chunk = new Seen(world, x, z);
                chunks.put(key, chunk);
                MinecraftForge.EVENT_BUS.post(new net.minecraftforge.event.world.ChunkEvent.Load(chunk));
            }
            return chunk;
        }

        @Override
        public Chunk loadChunk(int x, int z) {
            return provideChunk(x, z);
        }

        @Override
        public void unloadChunk(int x, int z) {
        }

        @Override
        public boolean unloadQueuedChunks() {
            return false;
        }
    }

    /** A chunk whose blocks are the server's, with the client's own block entities. */
    private static final class Seen extends Chunk {
        Seen(World world, int x, int z) {
            super(world, x, z);
            isChunkLoaded = true;
        }

        private BridgeChunk there() {
            return server().chunk(xPosition, zPosition);
        }

        @Override
        public Block getBlock(int x, int y, int z) {
            return there().getBlock(x, y, z);
        }

        @Override
        public int getBlockMetadata(int x, int y, int z) {
            return there().getBlockMetadata(x, y, z);
        }

        @Override
        public ExtendedBlockStorage[] getBlockStorageArray() {
            return there().getBlockStorageArray();
        }

        /** What client code expects a block to become, the server says. */
        @Override
        public boolean setBlockIDWithMetadata(int x, int y, int z, Block block, int meta) {
            return false;
        }

        @Override
        public boolean setBlockMetadata(int x, int y, int z, int meta) {
            return false;
        }

        @Override
        public void fillChunk(byte[] data, int sections, int more, boolean whole) {
        }

        @Override
        public int getSavedLightValue(net.minecraft.world.EnumSkyBlock kind, int x, int y, int z) {
            return there().getSavedLightValue(kind, x, y, z);
        }

        @Override
        public int getBlockLightValue(int x, int y, int z, int less) {
            return there().getBlockLightValue(x, y, z, less);
        }

        @Override
        public int getHeightValue(int x, int z) {
            return there().getHeightValue(x, z);
        }

        @Override
        public boolean canBlockSeeTheSky(int x, int y, int z) {
            return there().canBlockSeeTheSky(x, y, z);
        }

        @Override
        public net.minecraft.world.biome.BiomeGenBase getBiomeGenForWorldCoords(int x, int z, net.minecraft.world.biome.WorldChunkManager manager) {
            return BridgeWorld.biome();
        }

        @Override
        public TileEntity getTileEntityUnsafe(int x, int y, int z) {
            return getBlockTileEntityInChunk(x, y, z);
        }

        @Override
        @SuppressWarnings("unchecked")
        public TileEntity getBlockTileEntityInChunk(int x, int y, int z) {
            TileEntity real = there().getBlockTileEntityInChunk(x, y, z);
            if (real instanceof Storages.Far) {
                return real;
            }
            ChunkPosition at = new ChunkPosition(x, y, z);
            TileEntity mine = (TileEntity) chunkTileEntityMap.get(at);
            if (mine != null && (real == null || real.getClass() != mine.getClass())) {
                mine.invalidate();
                chunkTileEntityMap.remove(at);
                worldObj.loadedTileEntityList.remove(mine);
                mine = null;
            }
            if (mine == null && real != null) {
                Block block = getBlock(x, y, z);
                mine = block.createTileEntity(worldObj, getBlockMetadata(x, y, z));
                if (mine != null) {
                    mine.setWorldObj(worldObj);
                    mine.xCoord = xPosition << 4 | x;
                    mine.yCoord = y;
                    mine.zCoord = zPosition << 4 | z;
                    chunkTileEntityMap.put(at, mine);
                    mine.validate();
                    worldObj.addTileEntity(mine);
                    Sides.onServer(() -> {
                        try {
                            net.minecraft.network.Packet look = real.getDescriptionPacket();
                            BridgePlayer player = BridgeServer.joined(minecraft.thePlayer.getUniqueID());
                            if (look != null && player != null) {
                                player.playerNetServerHandler.sendPacket(look);
                            }
                        } catch (RuntimeException | LinkageError e) {
                            Bridge.once("the first look of " + real.getClass().getName(), e);
                        }
                        return null;
                    });
                }
            }
            return mine;
        }
    }

    // --- a tick ---

    static void tick(BridgeWorld world, JsonObject request, JsonObject done, List<BridgePlayer> players) {
        if (minecraft.thePlayer == null) {
            return;
        }
        BridgePlayer real = BridgeServer.joined(minecraft.thePlayer.getUniqueID());
        if (real == null || !players.contains(real) || real.worldObj != world) {
            return;
        }
        Sides.onClient(() -> {
            mirror(real);
            minecraft.theWorld.func_82738_a(world.getTotalWorldTime());
            minecraft.theWorld.worldInfo.setWorldTime(world.getWorldTime());
            if (request.get("keys") instanceof JsonObject keys) {
                keys(keys);
            }
            List<Entity> near = Neighbours.all();
            Set<Integer> horizons = new HashSet<>();
            near.forEach(e -> horizons.add(e.getEntityId()));
            near.addAll(Creatures.all(world));
            try {
                Mirrors.follow(minecraft, near);
                minecraft.renderEngine.listTickables.clear(); // moving textures: Horizon shows them, nobody sees these
                minecraft.inGameHasFocus = minecraft.currentScreen == null; // else some mods' controls wait for it
                minecraft.runTick();
                cpw.mods.fml.common.FMLCommonHandler.instance().onRenderTickStart(1);
            } catch (RuntimeException | LinkageError e) {
                Bridge.once("the client's tick", e);
            }
            Mirrors.ridden(minecraft, real, done);
            mirror(real);
            JsonArray drawn = tiles(world, real);
            if (drawn.size() > 0) {
                done.add("drawn", drawn);
            }
            JsonArray worn = Mirrors.worn(minecraft, horizons, real.horizon);
            if (worn.size() > 0) {
                done.add("worn", worn);
            }
            if (request.get("hud") instanceof JsonObject hud) {
                JsonArray size = hud.getAsJsonArray("size");
                done.add("hud", hud(size.get(0).getAsInt(), size.get(1).getAsInt()));
            }
            return null;
        });
        BridgeServer.settle();
    }

    /** What the player has in hand now is there for the client too, before a mod's screen asks for it. */
    static void holds(BridgePlayer real) {
        var mine = minecraft.thePlayer;
        if (mine != null && mine.getUniqueID().equals(real.getUniqueID())) {
            real.inventoryContainer.detectAndSendChanges();
            Sides.onClient(() -> {
                mirror(real);
                return null;
            });
        }
    }

    private static boolean quiet;

    /**
     * The window's half of a click, which a Java client runs before the server's: mods open their books
     * and other screens of their own only there. shortcut: sounds of that half alone are lost (the server's
     * half plays them too), when one is missed
     */
    static void half(BridgePlayer real, java.util.function.BiConsumer<World, net.minecraft.entity.player.EntityPlayer> what) {
        var mine = minecraft.thePlayer;
        if (mine == null || !mine.getUniqueID().equals(real.getUniqueID())) {
            return;
        }
        Sides.onClient(() -> {
            var held = net.minecraft.item.ItemStack.copyItemStack(mine.getCurrentEquippedItem());
            quiet = true;
            try {
                what.accept(minecraft.theWorld, mine);
                mine.clearItemInUse(); // a use over time is Horizon's to count
            } catch (RuntimeException | LinkageError e) {
                Bridge.problem(e);
            } finally {
                quiet = false;
                mine.inventory.setInventorySlotContents(mine.inventory.currentItem, held);
            }
            return null;
        });
    }

    /** The client's player is where the server's is: Horizon moves them. */
    private static void mirror(BridgePlayer real) {
        var mine = minecraft.thePlayer;
        mine.setPositionAndRotation(real.posX, real.posY + mine.yOffset, real.posZ, real.rotationYaw, real.rotationPitch);
        mine.lastTickPosX = mine.prevPosX = real.posX;
        mine.lastTickPosY = mine.prevPosY = real.posY + mine.yOffset;
        mine.lastTickPosZ = mine.prevPosZ = real.posZ;
        mine.prevRotationYaw = real.rotationYaw;
        mine.prevRotationPitch = real.rotationPitch;
        mine.rotationYawHead = mine.prevRotationYawHead = real.rotationYaw;
        mine.renderYawOffset = mine.prevRenderYawOffset = real.renderYawOffset;
        mine.motionX = mine.motionY = mine.motionZ = 0;
        mine.inventory.currentItem = real.inventory.currentItem;
        minecraft.playerController.setGameType(real.capabilities.isCreativeMode ? net.minecraft.world.WorldSettings.GameType.CREATIVE : net.minecraft.world.WorldSettings.GameType.SURVIVAL);
        mine.capabilities.isCreativeMode = real.capabilities.isCreativeMode;
        mine.setHealth(Math.max(1, real.getHealth())); // dying is Horizon's to show
        mine.experienceLevel = real.experienceLevel;
        mine.setSneaking(real.isSneaking());
    }

    // --- what the mods draw in the world ---

    private static final Map<Block, Boolean> BY_STATE = new HashMap<>();

    /** Whether the block's look depends on more than its number says: its block entity's data (a pipe's connections, a machine's front). */
    static boolean drawnByState(Block block) {
        return BY_STATE.computeIfAbsent(block, b -> {
            boolean tile = false;
            for (int meta = 0; meta < 16; meta++) {
                tile |= b.hasTileEntity(meta);
            }
            return tile && b.getRenderType() != -1 && (b.getRenderType() != 0 || Export.overrides(b, Block.class, "func_149673_e")
                    || Export.overrides(b, Block.class, "func_149720_d") || Export.overrides(b, Block.class, "func_149719_a"));
        });
    }

    private static final int SEEN = 64;
    /** What was last said to be drawn at each block. */
    private static final Map<At, String> DRAWN = new LinkedHashMap<>();

    private static JsonArray tiles(BridgeWorld world, BridgePlayer player) {
        JsonArray out = new JsonArray();
        Set<At> gone = new HashSet<>(DRAWN.keySet());
        TileEntityRendererDispatcher all = TileEntityRendererDispatcher.instance;
        all.cacheActiveRenderInfo(minecraft.theWorld, minecraft.renderEngine, minecraft.fontRendererObj, minecraft.thePlayer, 1);
        for (TileEntity real : world.tilesNear(player)) {
            At pos = new At(real.xCoord, real.yCoord, real.zCoord);
            double x = pos.x() - player.posX;
            double y = pos.y() - player.posY;
            double z = pos.z() - player.posZ;
            if (real.isInvalid() || x * x + y * y + z * z > SEEN * SEEN) {
                continue;
            }
            JsonArray ops = null;
            try {
                TileEntity mine = minecraft.theWorld.getTileEntity(pos.x(), pos.y(), pos.z());
                if (mine != null) {
                    ops = tile(all, mine, pos);
                }
            } catch (RuntimeException | LinkageError e) {
                Bridge.once("drawing " + real.getClass().getName(), e);
            }
            if (ops != null && ops.size() > 0) {
                gone.remove(pos);
                String now = Faces.pack(ops).toString();
                if (!now.equals(DRAWN.put(pos, now))) {
                    out.add(drawn(pos, ops));
                }
            }
        }
        for (At pos : gone) {
            DRAWN.remove(pos);
            out.add(drawn(pos, JsonNull.INSTANCE));
        }
        return out;
    }

    private static JsonObject drawn(At pos, JsonElement ops) {
        JsonObject one = new JsonObject();
        one.add("pos", pos.json());
        one.add("ops", ops);
        return one;
    }

    private static JsonArray tile(TileEntityRendererDispatcher all, TileEntity tile, At pos) {
        JsonArray ops = new JsonArray();
        Block block = minecraft.theWorld.getBlock(pos.x(), pos.y(), pos.z());
        if (drawnByState(block)) {
            Faces faces = new Faces(ops);
            for (Look.Face face : Look.block(new RenderBlocks(minecraft.theWorld), block, pos.x(), pos.y(), pos.z())) {
                faces.add(Sprites.name(face.sprite(), "block"), 4, face.corners(), face.argb(), false);
            }
        }
        if (all.hasSpecialRenderer(tile)) {
            Look.reset();
            TileEntityRendererDispatcher.staticPlayerX = all.field_147560_j = pos.x();
            TileEntityRendererDispatcher.staticPlayerY = all.field_147561_k = pos.y();
            TileEntityRendererDispatcher.staticPlayerZ = all.field_147558_l = pos.z();
            Drawing.world(() -> {
                for (int pass = 0; pass < 2; pass++) {
                    if (tile.shouldRenderInPass(pass)) {
                        ForgeHooksClient.setRenderPass(pass);
                        all.renderTileEntityAt(tile, 0, 0, 0, 1);
                    }
                }
                ForgeHooksClient.setRenderPass(-1);
            }).forEach(ops::add);
        }
        return ops;
    }

    /** What a mod's creature looks like now, around its feet; null when its renderer draws nothing. The calling thread is the server's. */
    static JsonArray drawn(Entity entity) {
        return Sides.onClient(() -> {
            try {
                RenderManager all = RenderManager.instance;
                if (minecraft.theWorld == null || all.getEntityRenderObject(entity) == null) {
                    return null;
                }
                all.cacheActiveRenderInfo(minecraft.theWorld, minecraft.renderEngine, minecraft.fontRendererObj, minecraft.thePlayer, null, minecraft.gameSettings, 1);
                RenderManager.renderPosX = entity.posX;
                RenderManager.renderPosY = entity.posY;
                RenderManager.renderPosZ = entity.posZ;
                Look.reset();
                JsonArray ops = Drawing.world(() -> all.renderEntityWithPosYaw(entity, 0, 0, 0, entity.rotationYaw, 1));
                return ops.size() == 0 ? null : Faces.pack(ops);
            } catch (RuntimeException | LinkageError e) {
                Bridge.once("drawing " + entity.getClass().getName(), e);
                return null;
            }
        });
    }

    // --- screens ---

    private static GuiScreen told;

    /** What every answer says of the player's screen. The calling thread is the server's. */
    static void answer(JsonObject done) {
        if (minecraft == null || link == null) {
            return;
        }
        GuiScreen now = minecraft.currentScreen instanceof GuiGameOver ? null : minecraft.currentScreen;
        JsonObject screen = new JsonObject();
        screen.addProperty("open", now != null);
        screen.addProperty("changed", now != told);
        if (now != null) {
            screen.addProperty("class", now.getClass().getName());
        }
        told = now;
        done.add("screen", screen);
        quiet();
        boolean waiting = !link.receivedPacketsQueue.isEmpty();
        for (NetworkManager end : new ArrayList<NetworkManager>(BridgeServer.current.getNetworkSystem().networkManagers)) {
            waiting |= !end.receivedPacketsQueue.isEmpty();
        }
        done.addProperty("pending", waiting);
    }

    private static void size(int width, int height) {
        if (minecraft.displayWidth != width || minecraft.displayHeight != height) {
            minecraft.displayWidth = width;
            minecraft.displayHeight = height;
            if (minecraft.currentScreen != null) {
                ScaledResolution scaled = scaled();
                minecraft.currentScreen.setWorldAndResolution(minecraft, scaled.getScaledWidth(), scaled.getScaledHeight());
            }
        }
    }

    private static ScaledResolution scaled() {
        return new ScaledResolution(minecraft, minecraft.displayWidth, minecraft.displayHeight);
    }

    static JsonArray render(int width, int height, int mouseX, int mouseY, float delta) {
        return Sides.onClient(() -> {
            size(width, height);
            GuiScreen screen = minecraft.currentScreen;
            if (screen == null) {
                return new JsonArray();
            }
            return Drawing.screen(width, height, () -> attempt(screen.getClass().getName(), () -> {
                if (!MinecraftForge.EVENT_BUS.post(new GuiScreenEvent.DrawScreenEvent.Pre(screen, mouseX, mouseY, delta))) {
                    screen.drawScreen(mouseX, mouseY, delta);
                }
                MinecraftForge.EVENT_BUS.post(new GuiScreenEvent.DrawScreenEvent.Post(screen, mouseX, mouseY, delta));
            }));
        });
    }

    private static void attempt(String what, Runnable draw) {
        try {
            draw.run();
        } catch (RuntimeException | LinkageError e) {
            Bridge.once("drawing " + what, e); // what it drew before is shown
        }
    }

    private static final Set<RenderGameOverlayEvent.ElementType> SURVIVAL = java.util.EnumSet.of(RenderGameOverlayEvent.ElementType.HEALTH, RenderGameOverlayEvent.ElementType.ARMOR, RenderGameOverlayEvent.ElementType.FOOD,
            RenderGameOverlayEvent.ElementType.HEALTHMOUNT, RenderGameOverlayEvent.ElementType.AIR, RenderGameOverlayEvent.ElementType.EXPERIENCE);

    /** What the mods draw over the game, without Minecraft's own part. */
    private static JsonArray hud(int width, int height) {
        size(width, height);
        RenderGameOverlayEvent parent = new RenderGameOverlayEvent(1, scaled(), 0, 0);
        return Drawing.screen(width, height, () -> {
            for (RenderGameOverlayEvent.ElementType part : RenderGameOverlayEvent.ElementType.values()) {
                if (!minecraft.playerController.shouldDrawHUD() && SURVIVAL.contains(part)) {
                    continue; // Minecraft's own HUD asks no mod about these in creative
                }
                if (part == RenderGameOverlayEvent.ElementType.TEXT) {
                    ArrayList<String> left = new ArrayList<>();
                    ArrayList<String> right = new ArrayList<>();
                    attempt("the overlay", () -> MinecraftForge.EVENT_BUS.post(new RenderGameOverlayEvent.Text(parent, left, right)));
                } else {
                    attempt("the overlay", () -> {
                        MinecraftForge.EVENT_BUS.post(new RenderGameOverlayEvent.Pre(parent, part));
                        MinecraftForge.EVENT_BUS.post(new RenderGameOverlayEvent.Post(parent, part));
                    });
                }
            }
            attempt("the overlay", () -> cpw.mods.fml.common.FMLCommonHandler.instance().onRenderTickEnd(1));
        });
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void sound(PlaySoundEvent17 event) {
        var sound = event.sound;
        event.result = null;
        if (!quiet && minecraft.thePlayer != null && sound != null) {
            boolean near = sound.getAttenuationType() == net.minecraft.client.audio.ISound.AttenuationType.NONE;
            Bridge.sound(server().name, Names.sound(sound.getSoundLocation().toString()), event.category == null ? "master" : event.category.getCategoryName(),
                    near ? minecraft.thePlayer.posX : sound.getXPosF(), near ? minecraft.thePlayer.posY : sound.getYPosF(),
                    near ? minecraft.thePlayer.posZ : sound.getZPosF(), sound.getVolume(), sound.getPitch());
        }
    }

    // --- the mods' keys ---

    static JsonArray keys(Export export) {
        JsonArray out = new JsonArray();
        List<net.minecraft.client.settings.KeyBinding> vanilla = java.util.Arrays.asList(
                new net.minecraft.client.settings.GameSettings().keyBindings);
        Set<String> theirs = new HashSet<>();
        vanilla.forEach(k -> theirs.add(k.getKeyDescription()));
        for (var key : minecraft.gameSettings.keyBindings) {
            if (theirs.contains(key.getKeyDescription())) {
                continue;
            }
            JsonObject o = new JsonObject();
            o.addProperty("name", key.getKeyDescription());
            o.addProperty("key", Input.name(key.getKeyCodeDefault()));
            o.addProperty("modifiers", 0);
            o.addProperty("category", key.getKeyCategory());
            out.add(o);
        }
        return out;
    }

    /** What Horizon says of the keys: {@code {"down": [names], "clicks": {name: times}}}. */
    private static void keys(JsonObject said) {
        if (said.has("raw") && minecraft.currentScreen == null) {
            Input.held(said.getAsJsonArray("raw"));
        }
        Set<String> down = new HashSet<>();
        said.getAsJsonArray("down").forEach(name -> down.add(name.getAsString()));
        JsonObject clicks = said.getAsJsonObject("clicks");
        for (var key : minecraft.gameSettings.keyBindings) {
            key.pressed = down.contains(key.getKeyDescription());
            if (clicks.has(key.getKeyDescription())) {
                key.pressTime = clicks.get(key.getKeyDescription()).getAsInt();
                cpw.mods.fml.common.FMLCommonHandler.instance().bus().post(new cpw.mods.fml.common.gameevent.InputEvent.KeyInputEvent());
            }
        }
    }

    // --- the mouse and the keys, put where the old game's code reads them ---

    static boolean input(JsonObject request) {
        return Sides.onClient(() -> {
            GuiScreen screen = minecraft.currentScreen;
            if (screen == null) {
                return false;
            }
            try {
                Input.put(minecraft, screen, request);
            } catch (RuntimeException | LinkageError | java.io.IOException e) {
                Bridge.problem(e);
            }
            return true;
        });
    }
}
