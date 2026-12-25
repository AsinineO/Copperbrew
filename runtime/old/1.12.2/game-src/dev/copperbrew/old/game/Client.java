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
        Drawing.install(minecraft);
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
            minecraft.networkManager = manager;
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
            if (System.nanoTime() > until || !minecraft.networkManager.isChannelOpen()) {
                throw new IllegalStateException("the player did not join: " + minecraft.networkManager.getExitMessage());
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
            if (minecraft.networkManager != null) {
                minecraft.networkManager.closeChannel(new net.minecraft.util.text.TextComponentString("closed"));
                minecraft.networkManager = null;
            }
            minecraft.integratedServer = null; // or it would wait for that to stop itself
            minecraft.loadWorld(null);
            minecraft.integratedServer = BridgeServer.current;
            minecraft.currentScreen = null;
            DRAWN.clear();
            return null;
        });
        BridgeServer.current.getNetworkSystem().terminateEndpoints();
        serverEnd = null;
    }

    /** Waits until what either side has sent has reached the other's queue. */
    static void quiet() {
        NetworkManager manager = minecraft.networkManager;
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
        if (minecraft.networkManager == null || minecraft.scheduledTasks.isEmpty() && minecraft.world != null) {
            return false;
        }
        return Sides.onClient(() -> {
            minecraft.networkManager.processReceivedPackets();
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
                task.run();
                try {
                    task.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    Bridge.problem(e.getCause());
                }
                world();
                if (minecraft.currentScreen instanceof GuiDownloadTerrain) {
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
        private final Map<Long, Seen> chunks = new HashMap<>();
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
            return chunks.computeIfAbsent(net.minecraft.util.math.ChunkPos.asLong(x, z) * 0x9E3779B97F4A7C15L, k -> new Seen(world, x, z));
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
            try {
                minecraft.runTick();
            } catch (RuntimeException | LinkageError e) {
                Bridge.once("the client's tick", e);
            }
            mirror(real);
            JsonArray drawn = tiles(world, real);
            if (drawn.size() > 0) {
                done.add("drawn", drawn);
            }
            if (request.get("hud") instanceof JsonObject hud) {
                JsonArray size = hud.getAsJsonArray("size");
                done.add("hud", hud(size.get(0).getAsInt(), size.get(1).getAsInt()));
            }
            return null;
        });
        BridgeServer.settle();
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
        mine.motionX = mine.motionY = mine.motionZ = 0;
        mine.inventory.currentItem = real.inventory.currentItem;
        mine.capabilities.isCreativeMode = real.capabilities.isCreativeMode;
        mine.setHealth(Math.max(1, real.getHealth())); // dying is Horizon's to show
        mine.experienceLevel = real.experienceLevel;
        mine.setSneaking(real.isSneaking());
    }

    // --- what the mods draw in the world ---

    private static final Map<Block, Boolean> BY_STATE = new HashMap<>();

    /** Whether the block's look depends on more than its state says: its block entity's data (a pipe's connections, a cover). */
    static boolean drawnByState(Block block) {
        return BY_STATE.computeIfAbsent(block, b -> b.getBlockState() instanceof ExtendedBlockState && b.hasTileEntity(b.getDefaultState()));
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
                String now = ops.toString();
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
        one.add("pos", Bridge.array(pos));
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
        TextureAtlasSprite sprite = Drawing.sprite(quad);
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
        faces.add(Models.name(sprite, "block"), 4, corners, tint | 0xFF000000, false);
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
                return ops.size() == 0 ? null : ops;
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
        if (minecraft == null || minecraft.networkManager == null) {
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

    /** What the mods draw over the game, without Minecraft's own part. */
    private static JsonArray hud(int width, int height) {
        size(width, height);
        RenderGameOverlayEvent parent = new RenderGameOverlayEvent(1, new ScaledResolution(minecraft));
        return Drawing.screen(width, height, () -> {
            for (RenderGameOverlayEvent.ElementType part : RenderGameOverlayEvent.ElementType.values()) {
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
        if (minecraft.player != null && sound != null) {
            try {
                sound.createAccessor(minecraft.getSoundHandler());
                boolean near = sound.getAttenuationType() == net.minecraft.client.audio.ISound.AttenuationType.NONE;
                Bridge.sound(server().name, sound.getSoundLocation().toString(), sound.getCategory(), near ? minecraft.player.posX : sound.getXPosF(),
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
            o.addProperty("key", name(key.getKeyCodeDefault()));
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

    private static String name(int code) {
        if (code < 0) {
            return "key.mouse." + new String[] {"left", "right", "middle"}[Math.min(2, code + 100)];
        }
        for (var known : KEYS.entrySet()) {
            if (known.getValue() == code) {
                return "key.keyboard." + known.getKey();
            }
        }
        return code == 0 ? "key.keyboard.unknown" : "key.keyboard." + Keyboard.getKeyName(code).toLowerCase(java.util.Locale.ROOT);
    }

    /** What Horizon says of the keys: {@code {"down": [names], "clicks": {name: times}}}. */
    private static void keys(JsonObject said) {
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
                input(screen, request);
            } catch (RuntimeException | LinkageError | java.io.IOException e) {
                Bridge.problem(e);
            }
            return true;
        });
    }

    private static double number(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsDouble() : 0;
    }

    /** The key pressed whose letter is still to come: this game hears both at once. */
    private static int letter;

    private static void input(GuiScreen screen, JsonObject request) throws ReflectiveOperationException, java.io.IOException {
        String kind = request.get("input").getAsString();
        int mods = (int) number(request, "mods");
        ByteBuffer down = (ByteBuffer) field(Keyboard.class, "keyDownBuffer").get(null);
        down.put(Keyboard.KEY_LSHIFT, (byte) ((mods & 3) != 0 ? 1 : 0));
        down.put(Keyboard.KEY_LCONTROL, (byte) ((mods & 192) != 0 ? 1 : 0));
        down.put(Keyboard.KEY_LMENU, (byte) ((mods & 768) != 0 ? 1 : 0));
        int button = (int) number(request, "button");
        switch (kind) {
            case "press":
                mouse(screen, request, button, true, 0);
                break;
            case "release":
                mouse(screen, request, button, false, 0);
                break;
            case "drag":
            case "move":
                mouse(screen, request, -1, false, 0);
                break;
            case "scroll":
                mouse(screen, request, -1, false, (int) Math.round(number(request, "dy") * 120));
                break;
            case "key": {
                int key = key(request.get("name").getAsString());
                String name = Keyboard.getKeyName(key);
                boolean writes = (mods & (192 | 768)) == 0 && request.get("name").getAsString().matches("key\\.keyboard\\.(.|space|comma|period|slash|semicolon|apostrophe|minus|equal|backslash|grave\\.accent|left\\.bracket|right\\.bracket|keypad\\.(\\d|decimal|add|subtract|multiply|divide))");
                down.put(key, (byte) 1);
                letter = key;
                if (!writes) {
                    char typed = key == Keyboard.KEY_ESCAPE ? 27 : key == Keyboard.KEY_BACK ? 8 : key == Keyboard.KEY_RETURN || key == Keyboard.KEY_NUMPADENTER ? 13
                            : key == Keyboard.KEY_TAB ? 9 : (mods & 192) != 0 && name != null && name.length() == 1 ? (char) (name.charAt(0) & 31) : 0;
                    keyboard(screen, key, typed, true);
                }
                break;
            }
            case "char":
                keyboard(screen, letter, (char) number(request, "codepoint"), true);
                letter = 0;
                break;
            case "key_release": {
                int key = key(request.get("name").getAsString());
                down.put(key, (byte) 0);
                keyboard(screen, key, (char) 0, false);
                break;
            }
            case "close":
                minecraft.player.closeScreen();
                break;
            default:
        }
    }

    private static Field field(Class<?> of, String name) throws ReflectiveOperationException {
        Field f = of.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static void mouse(GuiScreen screen, JsonObject request, int button, boolean pressed, int wheel) throws ReflectiveOperationException, java.io.IOException {
        int x = (int) number(request, "x");
        int y = minecraft.displayHeight - 1 - (int) number(request, "y");
        for (String at : new String[] {"x", "event_x"}) {
            field(Mouse.class, at).setInt(null, x);
        }
        for (String at : new String[] {"y", "event_y"}) {
            field(Mouse.class, at).setInt(null, y);
        }
        field(Mouse.class, "eventButton").setInt(null, button);
        field(Mouse.class, "eventState").setBoolean(null, pressed);
        field(Mouse.class, "event_dwheel").setInt(null, wheel);
        field(Mouse.class, "event_nanos").setLong(null, System.nanoTime());
        ByteBuffer buttons = (ByteBuffer) field(Mouse.class, "buttons").get(null);
        if (button >= 0 && button < buttons.capacity()) {
            buttons.put(button, (byte) (pressed ? 1 : 0));
        }
        if (!MinecraftForge.EVENT_BUS.post(new net.minecraftforge.client.event.GuiScreenEvent.MouseInputEvent.Pre(screen))) {
            screen.handleMouseInput();
            if (screen == minecraft.currentScreen) {
                MinecraftForge.EVENT_BUS.post(new net.minecraftforge.client.event.GuiScreenEvent.MouseInputEvent.Post(screen));
            }
        }
    }

    private static void keyboard(GuiScreen screen, int key, char typed, boolean pressed) throws ReflectiveOperationException, java.io.IOException {
        Object event = field(Keyboard.class, "current_event").get(null);
        field(event.getClass(), "key").setInt(event, key);
        field(event.getClass(), "character").setInt(event, typed);
        field(event.getClass(), "state").setBoolean(event, pressed);
        field(event.getClass(), "repeat").setBoolean(event, false);
        if (!MinecraftForge.EVENT_BUS.post(new net.minecraftforge.client.event.GuiScreenEvent.KeyboardInputEvent.Pre(screen))) {
            screen.handleKeyboardInput();
            if (screen == minecraft.currentScreen) {
                MinecraftForge.EVENT_BUS.post(new net.minecraftforge.client.event.GuiScreenEvent.KeyboardInputEvent.Post(screen));
            }
        }
    }

    private static final Map<String, Integer> KEYS = new HashMap<>();

    static {
        Object[][] named = {{"escape", Keyboard.KEY_ESCAPE}, {"enter", Keyboard.KEY_RETURN}, {"backspace", Keyboard.KEY_BACK}, {"left.shift", Keyboard.KEY_LSHIFT},
            {"right.shift", Keyboard.KEY_RSHIFT}, {"left.control", Keyboard.KEY_LCONTROL}, {"right.control", Keyboard.KEY_RCONTROL}, {"left.alt", Keyboard.KEY_LMENU},
            {"right.alt", Keyboard.KEY_RMENU}, {"page.up", Keyboard.KEY_PRIOR}, {"page.down", Keyboard.KEY_NEXT}, {"equal", Keyboard.KEY_EQUALS},
            {"left.bracket", Keyboard.KEY_LBRACKET}, {"right.bracket", Keyboard.KEY_RBRACKET}, {"grave.accent", Keyboard.KEY_GRAVE}, {"caps.lock", Keyboard.KEY_CAPITAL},
            {"keypad.enter", Keyboard.KEY_NUMPADENTER}, {"keypad.add", Keyboard.KEY_ADD}, {"keypad.subtract", Keyboard.KEY_SUBTRACT},
            {"keypad.multiply", Keyboard.KEY_MULTIPLY}, {"keypad.divide", Keyboard.KEY_DIVIDE}, {"keypad.decimal", Keyboard.KEY_DECIMAL}};
        for (Object[] one : named) {
            KEYS.put((String) one[0], (Integer) one[1]);
        }
        for (int i = 0; i < 10; i++) {
            KEYS.put("keypad." + i, Keyboard.getKeyIndex("NUMPAD" + i));
        }
    }

    /** A key as Horizon names it, by this game's number. */
    static int key(String name) {
        String plain = name.startsWith("key.keyboard.") ? name.substring("key.keyboard.".length()) : name;
        Integer known = KEYS.get(plain);
        return known != null ? known : Keyboard.getKeyIndex(plain.toUpperCase(java.util.Locale.ROOT));
    }
}
