package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import java.lang.reflect.Field;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiDownloadTerrain;
import net.minecraft.client.gui.GuiGameOver;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.multiplayer.ChunkProviderClient;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.network.NetHandlerLoginClient;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.entity.Entity;
import net.minecraft.network.EnumConnectionState;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.handshake.client.C00Handshake;
import net.minecraft.network.login.client.CPacketLoginStart;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.client.event.RenderTooltipEvent;
import net.minecraftforge.client.event.sound.PlaySoundEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.property.ExtendedBlockState;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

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
        var loader = net.minecraftforge.fml.common.Loader.instance();
        loader.setActiveModContainer(loader.getMinecraftModContainer()); // Forge asks whose the listener is
        MinecraftForge.EVENT_BUS.register(new Client());
        loader.setActiveModContainer(null);
    }

    /** The client's end of the line; the game forgets its own once the player is in the world. */
    private static NetworkManager manager;

    /** The first player joins, as over a network: every message of the mods goes the way it would. The calling thread is the server's. */
    static void join(GameProfile profile) {
        SocketAddress address = BridgeServer.current.getNetworkSystem().addLocalEndpoint();
        Sides.onClient(() -> {
            NetworkManager manager = NetworkManager.provideLocalClient(address);
            manager.setNetHandler(new NetHandlerLoginClient(manager, minecraft, null));
            C00Handshake hello = new C00Handshake(address.toString(), 0, EnumConnectionState.LOGIN);
            hello.hasFMLMarker = true; // as it is after being sent and read
            manager.sendPacket(hello);
            manager.sendPacket(new CPacketLoginStart(profile));
            minecraft.networkManager = Client.manager = manager;
            // The world is never drawn here: one buffer to draw it with, not the 92 of 10 MB each it would make by itself.
            minecraft.renderGlobal.renderDispatcher = new net.minecraft.client.renderer.chunk.ChunkRenderDispatcher(1);
            return null;
        });
        long until = System.nanoTime() + 30_000_000_000L;
        while (true) {
            BridgeServer.settle();
            BridgePlayer there = (BridgePlayer) BridgeServer.current.getPlayerList().getPlayerByUUID(profile.getId());
            if (there != null && there.connection != null && minecraft.player != null && minecraft.world != null) {
                there.connection = new BridgePlayer.Connection(BridgeServer.current, there.connection.netManager, there);
                BridgeServer.settle();
                return;
            }
            if (System.nanoTime() > until || !manager.isChannelOpen()) {
                throw new IllegalStateException("the player did not join: " + manager.getExitMessage());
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
            if (manager != null) {
                manager.closeChannel(new net.minecraft.util.text.TextComponentString("closed"));
                manager = minecraft.networkManager = null;
            }
            minecraft.integratedServer = null; // or it would wait for that to stop itself
            try {
                minecraft.loadWorld(null);
            } catch (RuntimeException | LinkageError e) { // a mod's loading screen, which has nothing to show here
                System.err.println("Copperbrew: a mod failed as the world was left: " + e);
            }
            minecraft.integratedServer = BridgeServer.current;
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
        NetworkManager manager = Client.manager;
        if (manager == null) {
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

    /** What has come for the client is done; whether there was anything. */
    static boolean settle() {
        if (manager == null || minecraft.scheduledTasks.isEmpty() && minecraft.world != null) {
            return false;
        }
        return Sides.onClient(() -> {
            manager.processReceivedPackets();
            boolean any = false;
            while (true) {
                FutureTask<?> task;
                synchronized (minecraft.scheduledTasks) {
                    task = minecraft.scheduledTasks.poll();
                }
                if (task == null) {
                    return any;
                }
                any = true;
                Object before = minecraft.world;
                task.run();
                try {
                    task.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    Bridge.problem(e.getCause());
                }
                world();
                // The loading screen, or what a mod shows instead: the game closes it once the player has a place.
                if (minecraft.currentScreen instanceof GuiDownloadTerrain || minecraft.world != before && minecraft.currentScreen != null) {
                    minecraft.displayGuiScreen(null);
                }
            }
        });
    }

    /** The client's world, when it is a new one, takes its blocks from the server's. */
    private static void world() {
        if (minecraft.world != null && !(minecraft.world.clientChunkProvider instanceof Chunks)) {
            minecraft.world.clientChunkProvider = new Chunks(minecraft.world);
            minecraft.world.chunkProvider = minecraft.world.clientChunkProvider;
            minecraft.world.eventListeners.clear(); // the terrain's renderer: Horizon draws it
        }
    }

    private static BridgeWorld server() {
        return minecraft.world == null ? null : BridgeServer.world(minecraft.world.provider.getDimension());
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
        public Chunk getLoadedChunk(int x, int z) {
            return provideChunk(x, z);
        }

        @Override
        public Chunk provideChunk(int x, int z) {
            long key = net.minecraft.util.math.ChunkPos.asLong(x, z) * 0x9E3779B97F4A7C15L;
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
        public boolean isChunkGeneratedAt(int x, int z) {
            return true;
        }

        @Override
        public boolean tick() {
            return false;
        }
    }

    /** A chunk whose blocks are the server's, with the client's own block entities. */
    private static final class Seen extends Chunk {
        Seen(World world, int x, int z) {
            super(world, x, z);
            loaded = true;
        }

        private BridgeChunk there() {
            return server().chunk(x, z);
        }

        @Override
        public IBlockState getBlockState(int x, int y, int z) {
            return there().getBlockState(x, y, z);
        }

        @Override
        public ExtendedBlockStorage[] getBlockStorageArray() {
            return there().getBlockStorageArray();
        }

        /** What client code expects a block to become, the server says. */
        @Override
        public IBlockState setBlockState(BlockPos pos, IBlockState state) {
            return null;
        }

        @Override
        public int getLightFor(net.minecraft.world.EnumSkyBlock kind, BlockPos pos) {
            return there().getLightFor(kind, pos);
        }

        @Override
        public int getLightSubtracted(BlockPos pos, int less) {
            return there().getLightSubtracted(pos, less);
        }

        @Override
        public int getHeightValue(int x, int z) {
            return there().getHeightValue(x, z);
        }

        @Override
        public boolean canSeeSky(BlockPos pos) {
            return there().canSeeSky(pos);
        }

        @Override
        public TileEntity getTileEntity(BlockPos pos, EnumCreateEntityType how) {
            TileEntity real = there().getTileEntity(pos, EnumCreateEntityType.CHECK);
            if (real instanceof Storages.Far) {
                return real;
            }
            TileEntity mine = tileEntities.get(pos);
            if (mine != null && (real == null || real.getClass() != mine.getClass())) {
                mine.invalidate();
                tileEntities.remove(pos);
                world.loadedTileEntityList.remove(mine);
                world.tickableTileEntities.remove(mine);
                mine = null;
            }
            if (mine == null && real != null) {
                IBlockState state = getBlockState(pos);
                mine = state.getBlock().createTileEntity(world, state);
                if (mine != null) {
                    mine.setWorld(world);
                    mine.setPos(pos.toImmutable());
                    tileEntities.put(pos.toImmutable(), mine);
                    mine.validate();
                    world.addTileEntity(mine);
                    mine.onLoad();
                    try {
                        mine.handleUpdateTag(real.getUpdateTag());
                    } catch (RuntimeException | LinkageError e) {
                        Bridge.once("the first look of " + real.getClass().getName(), e);
                    }
                }
            }
            return mine;
        }
    }

    // --- a tick ---

    static void tick(BridgeWorld world, JsonObject request, JsonObject done, List<BridgePlayer> players) {
        if (minecraft.player == null) {
            return;
        }
        BridgePlayer real = (BridgePlayer) BridgeServer.current.getPlayerList().getPlayerByUUID(minecraft.player.getUniqueID());
        if (real == null || !players.contains(real) || real.world != world) {
            return;
        }
        Sides.onClient(() -> {
            mirror(real);
            minecraft.world.setTotalWorldTime(world.getTotalWorldTime());
            minecraft.world.worldInfo.setWorldTime(world.getWorldTime());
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
                net.minecraftforge.fml.common.FMLCommonHandler.instance().onRenderTickStart(1);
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
        var mine = minecraft.player;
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
    static void half(BridgePlayer real, net.minecraft.util.EnumHand hand, java.util.function.BiConsumer<World, net.minecraft.entity.player.EntityPlayer> what) {
        var mine = minecraft.player;
        if (mine == null || !mine.getUniqueID().equals(real.getUniqueID())) {
            return;
        }
        Sides.onClient(() -> {
            var held = mine.getHeldItem(hand).copy();
            quiet = true;
            try {
                what.accept(minecraft.world, mine);
                mine.resetActiveHand(); // a use over time is Horizon's to count
            } catch (RuntimeException | LinkageError e) {
                Bridge.problem(e);
            } finally {
                quiet = false;
                mine.setHeldItem(hand, held);
            }
            return null;
        });
    }

    /** The client's player is where the server's is: Horizon moves them. */
    private static void mirror(BridgePlayer real) {
        var mine = minecraft.player;
        mine.setPositionAndRotation(real.posX, real.posY, real.posZ, real.rotationYaw, real.rotationPitch);
        mine.lastTickPosX = mine.prevPosX = real.posX;
        mine.lastTickPosY = mine.prevPosY = real.posY;
        mine.lastTickPosZ = mine.prevPosZ = real.posZ;
        mine.prevRotationYaw = real.rotationYaw;
        mine.prevRotationPitch = real.rotationPitch;
        mine.rotationYawHead = mine.prevRotationYawHead = real.rotationYaw;
        mine.renderYawOffset = mine.prevRenderYawOffset = real.renderYawOffset;
        mine.motionX = mine.motionY = mine.motionZ = 0;
        mine.inventory.currentItem = real.inventory.currentItem;
        minecraft.playerController.setGameType(real.capabilities.isCreativeMode ? net.minecraft.world.GameType.CREATIVE : net.minecraft.world.GameType.SURVIVAL);
        mine.capabilities.isCreativeMode = real.capabilities.isCreativeMode;
        mine.setHealth(Math.max(1, real.getHealth())); // dying is Horizon's to show
        mine.experienceLevel = real.experienceLevel;
        mine.setSneaking(real.isSneaking());
    }

    // --- what the mods draw in the world ---

    private static final Map<Block, Boolean> BY_STATE = new HashMap<>();

    /** Whether the block's look depends on more than its state says: its block entity's data (a pipe's connections, a cover). */
    static boolean drawnByState(Block block) {
        return BY_STATE.computeIfAbsent(block, b -> {
            try {
                return b.hasTileEntity(b.getDefaultState()) && (b.getBlockState() instanceof ExtendedBlockState || b.getClass() // or a mod's own kind of state
                        .getMethod("getExtendedState", IBlockState.class, net.minecraft.world.IBlockAccess.class, BlockPos.class).getDeclaringClass() != Block.class);
            } catch (ReflectiveOperationException | LinkageError e) {
                return false;
            }
        });
    }

    private static final int SEEN = 64;
    /** What was last said to be drawn at each block. */
    private static final Map<BlockPos, String> DRAWN = new LinkedHashMap<>();

    private static JsonArray tiles(BridgeWorld world, BridgePlayer player) {
        JsonArray out = new JsonArray();
        Set<BlockPos> gone = new HashSet<>(DRAWN.keySet());
        TileEntityRendererDispatcher all = TileEntityRendererDispatcher.instance;
        all.prepare(minecraft.world, minecraft.renderEngine, minecraft.fontRenderer, minecraft.player, null, 1);
        for (TileEntity real : new ArrayList<>(world.loadedTileEntityList)) {
            BlockPos pos = real.getPos();
            if (real.isInvalid() || pos.distanceSq(player.posX, player.posY, player.posZ) > SEEN * SEEN) {
                continue;
            }
            JsonArray ops = null;
            try {
                TileEntity mine = minecraft.world.getTileEntity(pos);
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
        for (BlockPos pos : gone) {
            DRAWN.remove(pos);
            out.add(drawn(pos, JsonNull.INSTANCE));
        }
        return out;
    }

    private static JsonObject drawn(BlockPos pos, JsonElement ops) {
        JsonObject one = new JsonObject();
        one.add("pos", Ops.array(pos));
        one.add("ops", ops);
        return one;
    }

    private static JsonArray tile(TileEntityRendererDispatcher all, TileEntity tile, BlockPos pos) {
        JsonArray ops = new JsonArray();
        IBlockState state = minecraft.world.getBlockState(pos);
        if (drawnByState(state.getBlock())) {
            model(ops, state, pos);
        }
        if (all.getRenderer(tile) != null) {
            TileEntityRendererDispatcher.staticPlayerX = all.entityX = pos.getX();
            TileEntityRendererDispatcher.staticPlayerY = all.entityY = pos.getY();
            TileEntityRendererDispatcher.staticPlayerZ = all.entityZ = pos.getZ();
            Drawing.world(() -> all.render(tile, 0, 0, 0, 1, -1, 1)).forEach(ops::add);
        }
        return ops;
    }

    /** The block's model with all it is told, whose faces are read as they are. */
    private static void model(JsonArray ops, IBlockState state, BlockPos pos) {
        Faces faces = new Faces(ops);
        IBlockState actual = state.getActualState(minecraft.world, pos);
        IBakedModel model = minecraft.getBlockRendererDispatcher().getModelForState(actual);
        IBlockState full = state.getBlock().getExtendedState(actual, minecraft.world, pos);
        try {
            for (BlockRenderLayer layer : BlockRenderLayer.values()) {
                if (state.getBlock().canRenderInLayer(actual, layer)) {
                    ForgeHooksClient.setRenderLayer(layer);
                    for (int side = 0; side <= 6; side++) {
                        EnumFacing face = side == 6 ? null : EnumFacing.byIndex(side);
                        if (face == null || actual.shouldSideBeRendered(minecraft.world, pos, face)) {
                            for (BakedQuad quad : model.getQuads(full, face, 0)) {
                                quad(faces, quad, actual, pos);
                            }
                        }
                    }
                }
            }
        } finally {
            ForgeHooksClient.setRenderLayer(null);
        }
    }

    private static void quad(Faces faces, BakedQuad quad, IBlockState state, BlockPos pos) {
        TextureAtlasSprite sprite = Pictures.sprite(quad);
        int[] data = quad.getVertexData();
        int size = quad.getFormat().getIntegerSize();
        int uv = quad.getFormat().getUvOffsetById(0) / 4;
        float[] corners = new float[20];
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 3; j++) {
                corners[i * 5 + j] = Float.intBitsToFloat(data[i * size + j]);
            }
            corners[i * 5 + 3] = (Float.intBitsToFloat(data[i * size + uv]) - sprite.getMinU()) / (sprite.getMaxU() - sprite.getMinU());
            corners[i * 5 + 4] = (Float.intBitsToFloat(data[i * size + uv + 1]) - sprite.getMinV()) / (sprite.getMaxV() - sprite.getMinV());
        }
        int tint = quad.hasTintIndex() ? minecraft.getBlockColors().colorMultiplier(state, minecraft.world, pos, quad.getTintIndex()) : -1;
        faces.add(Sprites.name(sprite, "block"), 4, corners, tint | 0xFF000000, false);
    }

    /** What a mod's creature looks like now, around its feet; null when its renderer draws nothing. The calling thread is the server's. */
    static JsonArray drawn(Entity entity) {
        return Sides.onClient(() -> {
            try {
                var all = minecraft.renderManager;
                if (minecraft.world == null || all.getEntityRenderObject(entity) == null) {
                    return null;
                }
                all.setRenderPosition(entity.posX, entity.posY, entity.posZ);
                all.setRenderShadow(false);
                JsonArray ops = Drawing.world(() -> all.renderEntity(entity, 0, 0, 0, entity.rotationYaw, 1, false));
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
        if (minecraft == null || manager == null) {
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
        done.addProperty("pending", !BridgeServer.current.futureTaskQueue.isEmpty());
    }

    private static void size(int width, int height) {
        if (minecraft.displayWidth != width || minecraft.displayHeight != height) {
            minecraft.displayWidth = width;
            minecraft.displayHeight = height;
            if (minecraft.currentScreen != null) {
                ScaledResolution scaled = new ScaledResolution(minecraft);
                minecraft.currentScreen.onResize(minecraft, scaled.getScaledWidth(), scaled.getScaledHeight());
            }
        }
    }

    static JsonArray render(int width, int height, int mouseX, int mouseY, float delta) {
        return Sides.onClient(() -> {
            size(width, height);
            GuiScreen screen = minecraft.currentScreen;
            if (screen == null) {
                return new JsonArray();
            }
            return Drawing.screen(width, height, () -> attempt(screen.getClass().getName(), () -> ForgeHooksClient.drawScreen(screen, mouseX, mouseY, delta)));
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
        RenderGameOverlayEvent parent = new RenderGameOverlayEvent(1, new ScaledResolution(minecraft));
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
            attempt("the overlay", () -> net.minecraftforge.fml.common.FMLCommonHandler.instance().onRenderTickEnd(1));
        });
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void tooltip(RenderTooltipEvent.Pre event) {
        if (Gl.recording()) {
            Gl.mark(new Drawing.Tip(new ArrayList<>(event.getLines()), event.getX(), event.getY()));
            event.setCanceled(true);
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void sound(PlaySoundEvent event) {
        var sound = event.getSound();
        event.setResultSound(null);
        if (!quiet && minecraft.player != null && sound != null) {
            try {
                sound.createAccessor(minecraft.getSoundHandler());
                boolean near = sound.getAttenuationType() == net.minecraft.client.audio.ISound.AttenuationType.NONE;
                Bridge.sound(server().name, sound.getSoundLocation().toString(), sound.getCategory().getName(), near ? minecraft.player.posX : sound.getXPosF(),
                        near ? minecraft.player.posY : sound.getYPosF(), near ? minecraft.player.posZ : sound.getZPosF(), sound.getVolume(), sound.getPitch());
            } catch (RuntimeException e) {
                Bridge.once("the sound " + sound.getSoundLocation(), e);
            }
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
            o.addProperty("modifiers", switch (key.getKeyModifierDefault().name()) {
                case "SHIFT" -> 1;
                case "CONTROL" -> 2;
                case "ALT" -> 4;
                default -> 0;
            });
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
                MinecraftForge.EVENT_BUS.post(new net.minecraftforge.fml.common.gameevent.InputEvent.KeyInputEvent());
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
