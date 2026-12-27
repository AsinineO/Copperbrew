package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.screens.MenuScreens;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.game.ClientboundContainerClosePacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityInLevelCallback;

/**
 * The mods' client-side code, run in Copperbrew next to their server-side code as in singleplayer
 * Minecraft: the packets one sends the other pass in memory, unencoded, as they do over
 * Minecraft's own in-memory connection. Their screens draw into a {@link BridgeGraphics}, which
 * Horizon replays, and Horizon's mouse and keyboard input on such a screen comes back to it.
 *
 * <p>The client objects mods reach for ({@code Minecraft.getInstance()}, its window, font, screen
 * manager, player, level and connection) are stand-ins allocated without their constructors, with
 * the fields mods read filled in; the player mirrors the {@link BridgePlayer} the server side has
 * for the local player.
 */
public final class BridgeClient {
    private Bridge bridge;
    /** The client made before any bridge, for loaders whose client set-up runs while mods load. */
    private static BridgeClient early;
    final StandInMinecraft minecraft;
    final Font font;
    private final StandInGui gui;
    private final StandInListener listener;
    private final StandInLevel clientLevel;
    private final StandInNarrator narrator;
    private StandInPlayer player;
    private BridgePlayer serverPlayer;
    private int width = 427;
    private int height = 240;
    private boolean screenChanged;
    private final ArrayDeque<Packet<?>> toServer = new ArrayDeque<>();
    private final ArrayDeque<Packet<?>> toClient = new ArrayDeque<>();

    private BridgeClient(Bridge bridge) throws ReflectiveOperationException, IOException {
        this.bridge = bridge;
        injectLanguage();
        this.font = BridgeFont.create();
        this.minecraft = Allocate.instance(StandInMinecraft.class);
        this.gui = Allocate.instance(StandInGui.class);
        this.listener = Allocate.instance(StandInListener.class);
        this.clientLevel = Allocate.instance(StandInLevel.class);
        // Its level data, as a client world has (item tooltips ask it the difficulty).
        var levelData = new ClientLevel.ClientLevelData(net.minecraft.world.Difficulty.NORMAL, false, false);
        levelData.setSpawn(net.minecraft.world.level.storage.LevelData.RespawnData.DEFAULT);
        set(net.minecraft.world.level.Level.class, clientLevel, "levelData", levelData);
        set(ClientLevel.class, clientLevel, "minecraft", minecraft);
        set(ClientLevel.class, clientLevel, "clientLevelData", levelData);
        this.narrator = Allocate.instance(StandInNarrator.class);
        minecraft.client = this;
        gui.client = this;
        listener.client = this;
        // The signed-in user (mods keep settings per player by it): offline until a player joins,
        // then that player (see follow).
        set(Minecraft.class, minecraft, "user", new net.minecraft.client.User("Player",
                net.minecraft.core.UUIDUtil.createOfflinePlayerUUID("Player"), "", java.util.Optional.empty(), java.util.Optional.empty()));
        set(Minecraft.class, minecraft, "font", font);
        set(Minecraft.class, minecraft, "gui", gui);
        set(Minecraft.class, minecraft, "textInputManager", Allocate.instance(StandInTextInput.class));
        StandInSounds sounds = Allocate.instance(StandInSounds.class);
        sounds.client = this;
        var engine = Allocate.instance(net.minecraft.client.sounds.SoundEngine.class);
        Allocate.fill(engine, null);
        set(net.minecraft.client.sounds.SoundManager.class, sounds, "soundEngine", engine); // silent: mods ask it what plays
        Allocate.fill(sounds, null);
        set(Minecraft.class, minecraft, "soundManager", sounds);
        BridgeServer.sided("setClient", minecraft);
        set(Gui.class, gui, "hud", Allocate.instance(StandInHud.class));
        try {
            set(Gui.class, gui, "screenLayers", new java.util.Stack<>());
        } catch (NoSuchFieldException absent) {
            // NeoForge's, for screens laid over screens.
        }
        com.mojang.blaze3d.platform.Window window = Allocate.instance(com.mojang.blaze3d.platform.Window.class);
        set(com.mojang.blaze3d.platform.Window.class, window, "focused", true); // else some mods' controls wait for it
        set(Minecraft.class, minecraft, "gameLoadFinished", true);
        set(Minecraft.class, minecraft, "window", window);
        set(Minecraft.class, minecraft, "gameDirectory", new java.io.File(System.getProperty("copperbrew.gameDir", ".")));
        // For mods that add packs of their own: nobody asks it for them yet.
        set(Minecraft.class, minecraft, "resourcePackRepository", new net.minecraft.server.packs.repository.PackRepository());
        set(Minecraft.class, minecraft, "levelExtractor", Allocate.instance(StandInExtractor.class));
        set(ClientLevel.class, clientLevel, "levelExtractor", minecraft.levelExtractor);
        set(ClientLevel.class, clientLevel, "dragonParts", new java.util.ArrayList<>());
        StandInChunks chunks = Allocate.instance(StandInChunks.class);
        chunks.of = clientLevel;
        set(ClientLevel.class, clientLevel, "chunkSource", chunks);
        // shortcut: always at the start of a tick, advance it if a mod's drawing between ticks looks jerky
        set(Minecraft.class, minecraft, "deltaTracker", new net.minecraft.client.DeltaTracker.Timer(20, 0, millis -> millis));
        set(Minecraft.class, minecraft, "atlasManager", BridgeAtlas.manager());
        BridgeModels.pictures(minecraft);
        StandInGameMode gameMode = Allocate.instance(StandInGameMode.class);
        gameMode.client = this;
        set(net.minecraft.client.multiplayer.MultiPlayerGameMode.class, gameMode, "minecraft", minecraft);
        minecraft.gameMode = gameMode;
        set(Level.class, clientLevel, "isClientSide", true);
        set(Level.class, clientLevel, "dimension", Level.OVERWORLD);
        minecraft.level = clientLevel;
        setStatic(Minecraft.class, "instance", minecraft);
        if (bridge != null) {
            finish();
        }
    }

    /**
     * What needs the mods loaded: the options (NeoForge's key mappings come from every mod), the
     * Fabric networking hook-up and Fabric's client-started event.
     */
    private void finish() throws ReflectiveOperationException {
        java.io.File optionsFolder = new java.io.File(System.getProperty("copperbrew.bridge.data", "."));
        set(Minecraft.class, minecraft, "options", new net.minecraft.client.Options(minecraft, optionsFolder));
        set(Minecraft.class, minecraft, "mouseHandler", new net.minecraft.client.MouseHandler(minecraft));
        setFabricAddon(listener);
        models();
        set(ClientLevel.class, clientLevel, "connection", listener);
        set(Minecraft.class, minecraft, "debugEntries", new net.minecraft.client.gui.components.debug.DebugScreenEntryList(
                optionsFolder, net.minecraft.util.datafix.DataFixers.getDataFixer()));
        Allocate.fill(clientLevel, null);
        Allocate.fill(listener, null);
        BridgeClientReload.runOnce(); // mods' overlays read what they loaded from the first frame
        try {
            // Minecraft's own constructor, with what the mods' hooks add to it: it needs the options.
            set(Gui.class, gui, "hud", new StandInHud(minecraft));
        } catch (RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the HUD's stand-in was not constructed: " + e);
        }
        resize(width, height);
        fireClientStarted();
    }

    /** The creatures' model shapes, which mods bake their own renderers from: once their layers are registered. */
    static void models() throws ReflectiveOperationException {
        var models = Allocate.instance(net.minecraft.client.resources.model.ModelManager.class);
        set(net.minecraft.client.resources.model.ModelManager.class, models, "entityModelSet", net.minecraft.client.model.geom.EntityModelSet.vanilla());
        set(Minecraft.class, Minecraft.getInstance(), "modelManager", models);
    }

    /**
     * Fabric's {@code ClientLifecycleEvents.CLIENT_STARTED}, which its hook in {@code Minecraft.run}
     * fires once the game is up: mods set up client-side things there (Balm registers its client
     * message handlers). The stand-in client never runs, so the bridge fires it.
     */
    private void fireClientStarted() {
        try {
            ClassLoader l = BridgeClient.class.getClassLoader();
            Class<?> events = Class.forName("net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents", true, l);
            Object event = events.getField("CLIENT_STARTED").get(null);
            Object invoker = Class.forName("net.fabricmc.fabric.api.event.Event", true, l).getMethod("invoker").invoke(event);
            Class<?> listenerType = Class.forName(
                    "net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents$ClientStarted", true, l);
            listenerType.getMethod("onClientStarted", Minecraft.class).invoke(invoker, minecraft);
        } catch (ClassNotFoundException e) {
            // No Fabric API.
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (bridge == null) {
                System.err.println("Copperbrew: a mod failed when told the client started: " + e.getCause());
            } else {
                bridge.note("a mod failed when told the client started: " + e.getCause());
                bridge.problem(e.getCause());
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    static BridgeClient create(Bridge bridge) throws ReflectiveOperationException, IOException {
        if (early != null && early.bridge == null) {
            early.bridge = bridge;
            injectLanguage(); // again: made before the mods loaded, it lacked their translations
            early.finish();
            return early;
        }
        return new BridgeClient(bridge);
    }

    /**
     * The client's stand-ins ({@code Minecraft.getInstance()} with its font, window, options and
     * screen manager) before mods load: NeoForge fires its client set-up events while mods load,
     * where mods read them (Tinkers' Construct reads the font). The bridge takes this client over
     * when the first player joins.
     */
    public static void installEarly() {
        if (early != null) {
            return;
        }
        try {
            early = new BridgeClient(null);
        } catch (ReflectiveOperationException | IOException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the client's stand-ins could not be made before mods load: " + e);
        }
    }

    // --- the local player ---

    /** The client side follows {@code player}: what it is sent arrives here, what it sends goes from it. */
    /**
     * A Java client's guess at a click on a block, before the server answers
     * ({@code MultiPlayerGameMode.performUseItemOn}): the block's own {@code useItemOn} in the
     * client's world, then {@code useWithoutItem} for the main hand when it says to try that.
     * Only for the mods' blocks (vanilla's, and the other loader's, which read here as vanilla
     * ones, Horizon guesses itself). Answers {@code "result"} when there is a block to ask.
     */
    void predictUse(JsonObject request, JsonObject done) {
        if (serverPlayer == null || player == null) {
            return;
        }
        var pos = new net.minecraft.core.BlockPos(request.getAsJsonArray("pos").get(0).getAsInt(),
                request.getAsJsonArray("pos").get(1).getAsInt(), request.getAsJsonArray("pos").get(2).getAsInt());
        var state = clientLevel.getBlockState(pos);
        if (net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).getNamespace().equals("minecraft")) {
            blind = pos; // or a block not read yet, which Horizon can't tell from the window's side
            return;
        }
        blind = null;
        var hand = Bridge.hand(request);
        var hit = Bridge.hit(request, pos);
        quiet = true;
        try {
            mirror();
            var stack = serverPlayer.getItemInHand(hand).copy();
            player.setItemInHand(hand, stack);
            var result = state.useItemOn(stack, clientLevel, player, hand, hit);
            if (result instanceof net.minecraft.world.InteractionResult.TryEmptyHandInteraction
                    && hand == net.minecraft.world.InteractionHand.MAIN_HAND) {
                result = state.useWithoutItem(clientLevel, player, hit);
            }
            done.addProperty("result", result instanceof net.minecraft.world.InteractionResult.Success success
                    ? switch (success.swingSource()) {
                        case SERVER_ONLY -> "success_server";
                        case NONE -> "consume";
                        default -> "success";
                    }
                    : result instanceof net.minecraft.world.InteractionResult.Fail ? "fail" : "pass");
            runLater();
            if (Bridge.DEBUG_USE) {
                System.err.println("Copperbrew: window's side of a click on " + state + ": " + done.get("result") + "; screen " + screen());
            }
        } catch (RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the client's guess at a click on " + state + " failed: " + e);
        } finally {
            quiet = false;
        }
    }

    /** While the window's half of a click runs: the server side's half plays its sounds. shortcut: sounds of the window's half alone are lost, when one is missed */
    private static boolean quiet;

    /**
     * The window's half of using the item in hand, which a Java client runs before the server's: mods open
     * their books and other screens of their own only there. Placing a block has none (Horizon guesses it).
     */
    void useItem(String action, BridgePlayer using, net.minecraft.world.InteractionHand hand, net.minecraft.world.phys.BlockHitResult hit) {
        if (using != serverPlayer || player == null) {
            return;
        }
        var stack = using.getItemInHand(hand).copy();
        if (!"use".equals(action) && stack.getItem() instanceof net.minecraft.world.item.BlockItem) {
            return;
        }
        quiet = true;
        try {
            mirror();
            player.setItemInHand(hand, stack);
            switch (action) {
                case "use_first" -> BridgeItems.useFirst(stack, new net.minecraft.world.item.context.UseOnContext(player, hand, hit));
                case "use_on" -> stack.useOn(new net.minecraft.world.item.context.UseOnContext(player, hand, hit));
                case "use" -> stack.use(clientLevel, player, hand);
                default -> {
                    return;
                }
            }
            player.stopUsingItem(); // a use over time is Horizon's to count
            runLater();
            if (Bridge.DEBUG_USE) {
                System.err.println("Copperbrew: window's side of " + action + " with " + stack + "; screen " + screen());
            }
        } catch (RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the window's side of using " + stack + " failed: " + e);
        } finally {
            quiet = false;
            player.setItemInHand(hand, using.getItemInHand(hand).copy());
        }
    }

    private final java.util.Queue<Runnable> later = new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** Runs what waits now; what those tasks put off waits for the next turn. */
    private void runLater() {
        for (int waiting = later.size(); waiting > 0; waiting--) {
            try {
                later.remove().run();
            } catch (RuntimeException | LinkageError e) {
                System.err.println("Copperbrew: a mod's task for the window failed: " + e);
            }
        }
    }

    private net.minecraft.core.BlockPos blind;

    /** The server side's turn with a click the client side could not see the block of: the client's is made up for (its own screens). */
    void catchUp(JsonObject request, BridgePlayer clicking) {
        if (blind != null && clicking == serverPlayer && blind.equals(Bridge.pos(request.getAsJsonArray("pos")))) {
            predictUse(request, new JsonObject());
        }
    }

    void follow(BridgePlayer player) {
        if (serverPlayer == player) {
            mirror();
            return;
        }
        serverPlayer = player;
        try {
            set(Minecraft.class, minecraft, "user", new net.minecraft.client.User(player.getGameProfile().name(),
                    player.getUUID(), "", java.util.Optional.empty(), java.util.Optional.empty()));
        } catch (ReflectiveOperationException | RuntimeException e) {
            // The offline user stays.
        }
        try {
            set(net.minecraft.client.multiplayer.ClientPacketListener.class, listener, "localGameProfile", player.getGameProfile());
            // Minecraft's own constructor runs, so what mods read of the player (or add to it) is there.
            this.player = new StandInPlayer(this);
            this.player.setUUID(player.getUUID());
            this.player.setId(player.getId());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        minecraft.player = this.player;
        placeCamera();
        mirror();
        tellAdvancements();
    }

    /**
     * {@code work} with a world and a player in the window, which mods' drawing code reads: none is open while
     * their models are described.
     */
    static void inWorld(Runnable work) {
        var minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.player != null) {
            work.run();
            return;
        }
        var level = minecraft.level;
        try {
            var client = early != null ? early : new BridgeClient(null);
            client.player = new StandInPlayer(client);
            client.placeCamera();
            minecraft.level = client.clientLevel;
            minecraft.player = client.player;
        } catch (Exception | LinkageError e) {
            System.err.println("Copperbrew: the mods' models are drawn without a world: " + e);
        }
        try {
            work.run();
        } finally {
            minecraft.player = null;
            minecraft.level = level;
        }
    }

    private void placeCamera() {
        if (camera == null) {
            // The game renderer only for its camera, which stands at the player's eyes.
            camera = new net.minecraft.client.Camera();
            try {
                var renderer = Allocate.instance(net.minecraft.client.renderer.GameRenderer.class);
                set(net.minecraft.client.renderer.GameRenderer.class, renderer, "mainCamera", camera);
                set(net.minecraft.client.renderer.GameRenderer.class, renderer, "gameRenderState",
                        new net.minecraft.client.renderer.state.GameRenderState());
                set(Minecraft.class, minecraft, "gameRenderer", renderer);
                BridgeModels.dispatcher().camera = camera;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** A client that joins is told every advancement; mods load what theirs unlock on it (Patchouli its books). */
    private void tellAdvancements() {
        try {
            var told = new net.minecraft.client.multiplayer.ClientAdvancements(minecraft, null);
            set(ClientPacketListener.class, listener, "advancements", told);
            told.update(new net.minecraft.network.protocol.game.ClientboundUpdateAdvancementsPacket(true,
                    bridge.server().getAdvancements().getAllAdvancements().stream().map(a -> new net.minecraft.network.protocol.game.ClientboundUpdateAdvancementsPacket.PositionedAdvancement(a, 0f, 0f)).toList(),
                    java.util.Set.of(), java.util.Map.of(), false));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            bridge.problem(e);
        }
    }

    private net.minecraft.client.Camera camera;

    BridgePlayer serverPlayer() {
        return serverPlayer;
    }

    /** The client player shows what the server player is now. */
    private void mirror() {
        if (player == null) {
            return;
        }
        player.setPosRaw(serverPlayer.getX(), serverPlayer.getY(), serverPlayer.getZ());
        player.setId(serverPlayer.getId());
        player.tickCount = serverPlayer.tickCount;
        player.setYRot(serverPlayer.getYRot());
        player.setXRot(serverPlayer.getXRot());
        player.setYHeadRot(serverPlayer.getYRot());
        player.setOldPosAndRot();
        player.getFoodData().setFoodLevel(serverPlayer.getFoodData().getFoodLevel());
        player.getFoodData().setSaturation(serverPlayer.getFoodData().getSaturationLevel());
        player.getActiveEffectsMap().clear();
        player.getActiveEffectsMap().putAll(serverPlayer.getActiveEffectsMap());
        try {
            set(net.minecraft.client.Camera.class, camera, "level", clientLevel);
            set(net.minecraft.client.Camera.class, camera, "entity", player);
            set(net.minecraft.client.Camera.class, camera, "position", serverPlayer.getEyePosition());
            set(net.minecraft.client.Camera.class, camera, "yRot", serverPlayer.getYRot());
            set(net.minecraft.client.Camera.class, camera, "xRot", serverPlayer.getXRot());
            set(net.minecraft.client.Camera.class, camera, "initialized", true);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        minecraft.gameMode.setLocalMode(minecraft.gameMode.getPlayerMode());
        player.experienceLevel = serverPlayer.experienceLevel;
        player.experienceProgress = serverPlayer.experienceProgress;
        player.totalExperience = serverPlayer.totalExperience;
        player.getAbilities().instabuild = serverPlayer.getAbilities().instabuild;
        player.getAbilities().mayfly = serverPlayer.getAbilities().mayfly;
        Inventory from = serverPlayer.getInventory();
        Inventory to = player.getInventory();
        for (int i = 0; i < Math.min(from.getContainerSize(), to.getContainerSize()); i++) {
            to.setItem(i, from.getItem(i).copy());
        }
        to.setSelectedSlot(from.getSelectedSlot());
    }

    // --- packets ---

    /** The server sent the local player a packet: it reaches the client side after the call. */
    void fromServer(Packet<?> packet) {
        if (DEBUG_PACKETS) {
            System.err.println("Copperbrew packet to client: " + describe(packet));
        }
        toClient.add(packet);
    }

    private static final boolean DEBUG_PACKETS = Boolean.getBoolean("copperbrew.debug.packets");

    private static String describe(Packet<?> packet) {
        return packet instanceof ClientboundCustomPayloadPacket custom ? "payload " + custom.payload().type().id()
                : packet.type().toString();
    }

    boolean pendingForServer() {
        return !toServer.isEmpty();
    }

    /** Runs the client side's handling of what the server sent, in order. */
    void deliverToClient() {
        boolean side = Sides.client(true);
        int guard = 0;
        while (!toClient.isEmpty() && guard++ < 10_000) {
            Packet<?> packet = toClient.poll();
            try {
                receive(packet);
            } catch (RuntimeException e) {
                bridge.note("client-side handling of " + packet.type() + " failed: " + e);
                bridge.problem(e);
            }
        }
        Sides.client(side);
    }

    private void receive(Packet<?> packet) {
        if (packet instanceof ClientboundCustomPayloadPacket custom) {
            CustomPacketPayload payload = custom.payload();
            boolean handled = BridgeNetworking.get().receiveOnClient(payload, this);
            if (DEBUG_PACKETS) {
                System.err.println("Copperbrew payload " + payload.type().id() + " on the client: " + (handled ? "handled" : "no handler")
                        + "; screen " + (screen() == null ? "none" : screen().getClass().getName()));
            }
            if (!handled) {
                bridge.note("no client-side receiver for " + payload.type().id());
            }
        } else if (packet instanceof ClientboundOpenScreenPacket open) {
            BridgeModels.registerOnce();
            MenuScreens.create(open.getType(), minecraft, open.getContainerId(), open.getTitle());
        } else if (packet instanceof ClientboundContainerClosePacket) {
            gui.setScreen(null);
        } else if (packet instanceof net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket content) {
            // The open menu's slots, as the client's handleContainerContent fills them.
            var menu = openMenu(content.containerId());
            if (menu != null) {
                menu.initializeContents(content.stateId(), content.items(), content.carriedItem());
            }
        } else if (packet instanceof net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket slot) {
            var menu = openMenu(slot.getContainerId());
            if (menu != null && slot.getSlot() >= 0 && slot.getSlot() < menu.slots.size()) {
                menu.setItem(slot.getSlot(), slot.getStateId(), slot.getItem());
            }
        } else if (packet instanceof net.minecraft.network.protocol.game.ClientboundSetCursorItemPacket cursor) {
            if (player != null && player.containerMenu != null) {
                player.containerMenu.setCarried(cursor.contents());
            }
        } else if (packet instanceof net.minecraft.network.protocol.game.ClientboundContainerSetDataPacket data) {
            var menu = openMenu(data.getContainerId());
            if (menu != null) {
                menu.setData(data.getId(), data.getValue());
            }
        }
    }

    /** The client's open menu if it has this id. */
    private net.minecraft.world.inventory.AbstractContainerMenu openMenu(int id) {
        if (player == null || player.containerMenu == null) {
            return null;
        }
        return player.containerMenu.containerId == id ? player.containerMenu : null;
    }

    /** Runs the server side's handling of what the client side sent: on Horizon's server thread. */
    void deliverToServer() {
        boolean side = Sides.client(false);
        runLater();
        int guard = 0;
        while (!toServer.isEmpty() && guard++ < 10_000) {
            Packet<?> packet = toServer.poll();
            try {
                if (packet instanceof ServerboundCustomPayloadPacket custom) {
                    CustomPacketPayload payload = custom.payload();
                    if (!BridgeNetworking.get().receiveOnServer(payload, this)) {
                        bridge.note("no server-side receiver for " + payload.type().id());
                    }
                } else if (packet instanceof ServerboundContainerClosePacket close) {
                    // A close for a menu that is no longer open (a newer one replaced it) is old news.
                    if (serverPlayer.containerMenu.containerId == close.getContainerId()) {
                        if (Boolean.getBoolean("copperbrew.debug.use")) {
                            System.err.println("Copperbrew close: menu " + serverPlayer.containerMenu + " carrying " + serverPlayer.containerMenu.getCarried());
                        }
                        serverPlayer.doCloseContainer();
                    } else if (Boolean.getBoolean("copperbrew.debug.use")) {
                        System.err.println("Copperbrew close: old menu " + close.getContainerId() + ", open " + serverPlayer.containerMenu.containerId);
                    }
                } else if (packet instanceof net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket command
                        && command.getAction() == net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket.Action.OPEN_INVENTORY) {
                    if (serverPlayer.getVehicle() instanceof net.minecraft.world.entity.HasCustomInventoryScreen holds) {
                        holds.openCustomInventoryScreen(serverPlayer);
                    }
                } else {
                    bridge.note("packet to the server not handled: " + packet.type());
                }
            } catch (RuntimeException e) {
                bridge.note("server-side handling of " + packet.type() + " failed: " + e);
                bridge.problem(e);
            }
        }
        Sides.client(side);
        deliverToClient();
    }

    /** The client side's {@code Minecraft}, its player, and the server side's player. */
    Object minecraft() {
        return minecraft;
    }

    /** The client side's connection to the server (the stand-in packet listener). */
    Object listener() {
        return listener;
    }

    StandInPlayer clientPlayer() {
        return player;
    }

    BridgePlayer serverSidePlayer() {
        return serverPlayer;
    }

    Bridge bridge() {
        return bridge;
    }

    /** Sends a payload to the other side: from the client to the server, or back. */
    void send(CustomPacketPayload payload, boolean fromClient) {
        if (fromClient) {
            toServer.add(new ServerboundCustomPayloadPacket(payload));
        } else {
            toClient.add(new ClientboundCustomPayloadPacket(payload));
        }
    }

    // --- screens ---

    Screen screen() {
        return gui.current;
    }

    /** Whether a screen opened or closed since the last call; cleared by the call. */
    boolean takeScreenChanged() {
        boolean changed = screenChanged;
        screenChanged = false;
        return changed;
    }

    private void resize(int width, int height) {
        this.width = width;
        this.height = height;
        com.mojang.blaze3d.platform.Window window = minecraft.getWindow();
        try {
            set(com.mojang.blaze3d.platform.Window.class, window, "guiScaledWidth", width);
            set(com.mojang.blaze3d.platform.Window.class, window, "guiScaledHeight", height);
            set(com.mojang.blaze3d.platform.Window.class, window, "guiScale", 2);
            set(com.mojang.blaze3d.platform.Window.class, window, "framebufferWidth", width * 2);
            set(com.mojang.blaze3d.platform.Window.class, window, "framebufferHeight", height * 2);
            set(com.mojang.blaze3d.platform.Window.class, window, "windowedWidth", width * 2);
            set(com.mojang.blaze3d.platform.Window.class, window, "windowedHeight", height * 2);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        Screen screen = screen();
        if (screen != null) {
            screen.resize(width, height);
        }
    }

    /** What the player's crosshair is on, as Horizon's window sees it: a client's {@code hitResult}. */
    void aim(JsonObject seen) {
        var eyes = serverPlayer.getEyePosition();
        var aim = seen.has("aim") ? seen.getAsJsonObject("aim") : null;
        var entity = aim != null && aim.has("entity") ? clientLevel.getEntity(aim.get("entity").getAsInt()) : null;
        minecraft.crosshairPickEntity = entity;
        if (entity != null) {
            JsonArray at = aim.getAsJsonArray("hit");
            minecraft.hitResult = new net.minecraft.world.phys.EntityHitResult(entity, new net.minecraft.world.phys.Vec3(
                    at.get(0).getAsDouble(), at.get(1).getAsDouble(), at.get(2).getAsDouble()));
        } else if (aim != null && aim.has("pos")) {
            JsonArray p = aim.getAsJsonArray("pos");
            minecraft.hitResult = Bridge.hit(aim, new net.minecraft.core.BlockPos(
                    p.get(0).getAsInt(), p.get(1).getAsInt(), p.get(2).getAsInt()));
        } else {
            var end = eyes.add(serverPlayer.getViewVector(1).scale(serverPlayer.blockInteractionRange()));
            minecraft.hitResult = net.minecraft.world.phys.BlockHitResult.miss(end,
                    serverPlayer.getDirection(), net.minecraft.core.BlockPos.containing(end));
        }
        mirror();
    }

    /**
     * What the mods draw over the game: Minecraft's own HUD runs, with every mod's hooks and layers
     * in it, and {@link GuiOps#modsOnly} keeps the mods' part.
     * shortcut: a mod that hides part of Minecraft's HUD does not hide Horizon's, until gui_layer_pre asks it.
     */
    JsonArray hud(JsonArray size) throws ReflectiveOperationException {
        int w = size.get(0).getAsInt();
        int h = size.get(1).getAsInt();
        if (w != width || h != height) {
            resize(w, h);
        }
        BridgeGraphics graphics = BridgeGraphics.create(this, w, h, -1, -1);
        graphics.draw.modsOnly = true;
        try {
            gui.hud.tick(false);
            gui.hud.extractRenderState(graphics, minecraft.getDeltaTracker());
        } catch (RuntimeException | LinkageError e) {
            graphics.draw.unwind();
            if (FAILED_FRAMES.add("hud: " + e)) {
                System.err.println("Copperbrew: the HUD failed partway through drawing: " + e);
                StackTraceElement[] trace = e.getStackTrace();
                for (int i = 0; i < Math.min(8, trace.length); i++) {
                    System.err.println("    at " + trace[i]);
                }
            }
        }
        return graphics.draw.ops();
    }

    /** One frame of the open screen: its draw ops. */
    JsonArray render(int width, int height, int mouseX, int mouseY, float delta) throws ReflectiveOperationException {
        if (width != this.width || height != this.height) {
            resize(width, height);
        }
        Screen screen = screen();
        if (screen == null) {
            return new JsonArray();
        }
        mirror();
        BridgeGraphics graphics = BridgeGraphics.create(this, width, height, mouseX, mouseY);
        try {
            screen.extractRenderStateWithTooltipAndSubtitles(graphics, mouseX, mouseY, delta);
        } catch (RuntimeException | LinkageError e) {
            // Something of the client the bridge stands in for is missing: what the screen drew
            // before it is shown rather than nothing, and the failure told once per screen.
            graphics.draw.unwind();
            String key = screen.getClass().getName() + ": " + e;
            if (FAILED_FRAMES.add(key)) {
                System.err.println("Copperbrew: " + screen.getClass().getName() + " failed partway through drawing: " + e);
                StackTraceElement[] trace = e.getStackTrace();
                for (int i = 0; i < Math.min(8, trace.length); i++) {
                    System.err.println("    at " + trace[i]);
                }
            }
        }
        return graphics.draw.ops();
    }

    private static final Set<String> FAILED_FRAMES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    void tick() {
        runLater();
        Screen screen = screen();
        if (screen != null) {
            screen.tick();
        }
    }

    private int lastPressButton = -1;
    private long lastPressTime;

    /** Horizon's input on the open screen; true when the screen used it. */
    boolean input(JsonObject request) {
        Screen screen = screen();
        if (screen == null) {
            return false;
        }
        String kind = request.get("input").getAsString();
        double x = number(request, "x");
        double y = number(request, "y");
        int button = (int) number(request, "button");
        int mods = (int) number(request, "mods");
        if (Boolean.getBoolean("copperbrew.debug.use") && !"move".equals(kind)) {
            System.err.println("Copperbrew input: " + kind + " button " + button + " at " + x + "," + y + " mods " + mods);
        }
        return switch (kind) {
            case "press" -> {
                // A double click as Minecraft's MouseHandler tells one: the same button again within 250 ms.
                long now = System.currentTimeMillis();
                boolean twice = button == lastPressButton && now - lastPressTime < 250;
                lastPressButton = button;
                lastPressTime = now;
                boolean used = screen.mouseClicked(new MouseButtonEvent(x, y, new MouseButtonInfo(button, mods)), twice);
                yield used;
            }
            case "release" -> screen.mouseReleased(new MouseButtonEvent(x, y, new MouseButtonInfo(button, mods)));
            case "drag" -> screen.mouseDragged(new MouseButtonEvent(x, y, new MouseButtonInfo(button, mods)),
                    number(request, "dx"), number(request, "dy"));
            case "scroll" -> screen.mouseScrolled(x, y, number(request, "dx"), number(request, "dy"));
            case "move" -> {
                screen.mouseMoved(x, y);
                yield false;
            }
            case "key" -> screen.keyPressed(new KeyEvent(key(request), 0, mods));
            case "key_release" -> screen.keyReleased(new KeyEvent(key(request), 0, mods));
            case "char" -> screen.charTyped(new CharacterEvent((int) number(request, "codepoint")));
            case "close" -> {
                screen.onClose();
                if (screen() == screen) {
                    gui.setScreen(null);
                }
                yield true;
            }
            default -> false;
        };
    }

    /** A key Horizon names ({@code key.keyboard.escape}) as Minecraft's key code. */
    private static int key(JsonObject request) {
        if (request.has("name")) {
            return com.mojang.blaze3d.platform.InputConstants.getKey(request.get("name").getAsString()).getValue();
        }
        return (int) number(request, "key");
    }

    private static double number(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsDouble() : 0;
    }

    // --- set-up ---

    /**
     * Minecraft's client translates with every resource pack's language file; the mods' screens
     * measure their text after translating it, so the bridge loads the same: Minecraft's English
     * file, then each mod's.
     */
    private static void injectLanguage() throws ReflectiveOperationException, IOException {
        Map<String, String> translations = new HashMap<>();
        Set<String> namespaces = new TreeSet<>();
        namespaces.add("minecraft");
        try {
            Class<?> fabric = Class.forName("net.fabricmc.loader.api.FabricLoader", true, BridgeClient.class.getClassLoader());
            Object loader = fabric.getMethod("getInstance").invoke(null);
            ClassLoader l = BridgeClient.class.getClassLoader();
            var getMetadata = Class.forName("net.fabricmc.loader.api.ModContainer", true, l).getMethod("getMetadata");
            var getId = Class.forName("net.fabricmc.loader.api.metadata.ModMetadata", true, l).getMethod("getId");
            for (Object mod : (java.util.Collection<?>) fabric.getMethod("getAllMods").invoke(loader)) {
                namespaces.add((String) getId.invoke(getMetadata.invoke(mod)));
            }
        } catch (ClassNotFoundException e) {
            // Not a Fabric game: the registries' namespaces are enough.
        }
        for (var registry : net.minecraft.core.registries.BuiltInRegistries.REGISTRY) {
            registry.keySet().forEach(id -> namespaces.add(id.getNamespace()));
        }
        ClassLoader loader = BridgeClient.class.getClassLoader();
        for (String namespace : namespaces) {
            var files = loader.getResources("assets/" + namespace + "/lang/en_us.json");
            while (files.hasMoreElements()) {
                try (InputStream in = files.nextElement().openStream()) {
                    net.minecraft.locale.Language.loadFromJson(in, translations::put);
                } catch (RuntimeException e) {
                    // A broken file: Minecraft skips it too.
                }
            }
        }
        var constructor = net.minecraft.client.resources.language.ClientLanguage.class
                .getDeclaredConstructor(Map.class, boolean.class);
        constructor.setAccessible(true);
        net.minecraft.locale.Language.inject(constructor.newInstance(translations, false));
    }

    private static void setFabricAddon(ClientPacketListener listener) throws ReflectiveOperationException {
        Class<?> addonType;
        try {
            addonType = Class.forName("net.fabricmc.fabric.impl.networking.client.ClientPlayNetworkAddon", false,
                    BridgeClient.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            return; // No Fabric API (a NeoForge game).
        }
        Object addon = Allocate.instance(addonType);
        for (Class<?> c = addonType; c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getName().equals("sendableChannels")) {
                    f.setAccessible(true);
                    f.set(addon, BridgeConnection.everyChannel());
                }
            }
        }
        for (Field f : ClientPacketListener.class.getDeclaredFields()) {
            if (f.getType() == addonType) {
                f.setAccessible(true);
                f.set(listener, addon);
            }
        }
        var setter = Class.forName("net.fabricmc.fabric.impl.networking.client.ClientNetworkingImpl", true,
                BridgeClient.class.getClassLoader()).getDeclaredMethod("setClientPlayAddon", addonType);
        setter.invoke(null, addon);
    }

    static void set(Class<?> owner, Object target, String name, Object value) throws ReflectiveOperationException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static void setStatic(Class<?> owner, String name, Object value) throws ReflectiveOperationException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        f.set(null, value);
    }

    // --- stand-ins ---

    /** {@code Minecraft.getInstance()}. */
    static class StandInMinecraft extends Minecraft {
        private net.minecraft.client.color.block.BlockColors blockColors;

        /** With the mods' own, which register as it is made: on first use, once the mods are up. */
        @Override
        public net.minecraft.client.color.block.BlockColors getBlockColors() {
            if (blockColors == null) {
                blockColors = net.minecraft.client.color.block.BlockColors.createDefault();
            }
            return blockColors;
        }

        BridgeClient client;

        @SuppressWarnings("unused")
        private StandInMinecraft() {
            super(null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public ClientPacketListener getConnection() {
            return client.listener;
        }

        @Override
        public boolean isSameThread() {
            return true;
        }

        @Override
        public net.minecraft.client.renderer.entity.EntityRenderDispatcher getEntityRenderDispatcher() {
            try {
                return BridgeModels.dispatcher();
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        /** NeoForge's addition. */
        public net.minecraft.client.renderer.block.BlockModelResolver getBlockModelResolver() {
            return new net.minecraft.client.renderer.block.BlockModelResolver(getModelManager());
        }

        @Override
        public net.minecraft.client.renderer.item.ItemModelResolver getItemModelResolver() {
            return new net.minecraft.client.renderer.item.ItemModelResolver(getModelManager());
        }

        @Override
        public net.minecraft.client.resources.model.ModelManager getModelManager() {
            try {
                return BridgeModels.modelManager();
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void execute(Runnable task) {
            task.run();
        }

        /** Tasks for the window's next turn (Create opens its screens so). */
        @Override
        public void schedule(Runnable task) {
            client.later.add(task);
        }

        @Override
        public boolean hasSingleplayerServer() {
            return true;
        }

        private net.minecraft.server.packs.resources.ResourceManager resources;

        @Override
        public net.minecraft.server.packs.resources.ResourceManager getResourceManager() {
            if (resources == null) {
                resources = new BridgeResources();
            }
            return resources;
        }

        @Override
        public net.minecraft.client.GameNarrator getNarrator() {
            return client.narrator;
        }

        /** The window's text input (IME) state: Horizon's own window has it. */
        @Override
        public void onTextInputFocusChange(net.minecraft.client.gui.components.events.GuiEventListener listener, boolean focused) {
        }

        @Override
        public net.minecraft.client.InputType getLastInputType() {
            return net.minecraft.client.InputType.MOUSE;
        }
    }

    /** The screen manager: the screen open on the local player's client. */
    static class StandInGui extends Gui {
        BridgeClient client;
        Screen current;

        @SuppressWarnings("unused")
        private StandInGui() {
            super(null, null, null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public Screen screen() {
            return current;
        }

        @Override
        public void setScreen(Screen screen) {
            Screen old = current;
            if (old != null && old != screen) {
                old.removed();
            }
            current = screen;
            client.screenChanged = true;
            if (screen != null) {
                screen.added();
                screen.init(client.width, client.height);
            }
        }
    }

    /** The window's text input (IME) area: Horizon's own window handles typing. */
    static class StandInTextInput extends com.mojang.blaze3d.platform.TextInputManager {
        @SuppressWarnings("unused")
        private StandInTextInput() {
            super(null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public void setTextInputArea(int x, int y, int width, int height) {
        }

        @Override
        public void startTextInput(Object owner) {
        }

        @Override
        public void stopTextInput(Object owner) {
        }

        @Override
        public void stopTextInput() {
        }

        @Override
        public void onTextInputFocusChange(Object owner, boolean focused) {
        }
    }

    /** Client-side sounds (a button's click): Horizon plays them to the local player. */
    static class StandInSounds extends net.minecraft.client.sounds.SoundManager {
        BridgeClient client;

        @SuppressWarnings("unused")
        private StandInSounds() {
            super(null);
            throw new AssertionError("allocated, never constructed");
        }

        /** None are known here: a sound resolves to the empty one, not to nothing. */
        @Override
        public net.minecraft.client.sounds.WeighedSoundEvents getSoundEvent(net.minecraft.resources.Identifier sound) {
            return null;
        }

        @Override
        public net.minecraft.client.sounds.SoundEngine.PlayResult play(net.minecraft.client.resources.sounds.SoundInstance sound) {
            sound.getOrResolve(this); // mods ask how loud it is afterwards
            if (client.serverPlayer != null && !quiet) {
                client.bridge.toPlayer(client.serverPlayer, "ui_sound", o -> {
                    o.addProperty("sound", sound.getIdentifier().toString());
                    o.addProperty("volume", 0.25f);
                    o.addProperty("pitch", 1.0f);
                });
            }
            return net.minecraft.client.sounds.SoundEngine.PlayResult.NOT_STARTED;
        }

        // shortcut: a sound that follows something (an engine's hum) is not heard, play it in Horizon when one is missed
        @Override
        public void queueTickingSound(net.minecraft.client.resources.sounds.TickableSoundInstance sound) {
        }

        @Override
        public void playDelayed(net.minecraft.client.resources.sounds.SoundInstance sound, int ticks) {
            play(sound);
        }

        @Override
        public void stop(net.minecraft.client.resources.sounds.SoundInstance sound) {
        }

        @Override
        public void stop(net.minecraft.resources.Identifier sound, net.minecraft.sounds.SoundSource source) {
        }

        @Override
        public void resume() {
        }

        @Override
        public void stop() {
        }

        @Override
        public boolean isActive(net.minecraft.client.resources.sounds.SoundInstance sound) {
            return false;
        }
    }

    /** The narrator, off. */
    static class StandInNarrator extends net.minecraft.client.GameNarrator {
        @SuppressWarnings("unused")
        private StandInNarrator() {
            super(null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public boolean isActive() {
            return false;
        }

        @Override
        public void sayChatQueued(Component message) {
        }

        @Override
        public void saySystemChatQueued(Component message) {
        }

        @Override
        public void saySystemQueued(Component message) {
        }

        @Override
        public void saySystemNow(Component message) {
        }

        @Override
        public void saySystemNow(String message) {
        }

        @Override
        public void clear() {
        }
    }

    /** The in-game HUD, which the bridge does not draw: Horizon draws its own. */
    static class StandInHud extends net.minecraft.client.gui.Hud {
        private StandInHud(Minecraft minecraft) {
            super(minecraft);
        }

        @Override
        public void extractDeferredSubtitles() {
        }
    }

    /** The client's connection: what mods' client code sends reaches the server side's receivers. */
    static class StandInListener extends ClientPacketListener {
        BridgeClient client;

        @SuppressWarnings("unused")
        private StandInListener() {
            super(null, null, null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public void send(Packet<?> packet) {
            client.toServer.add(packet);
        }

        @Override
        public RegistryAccess.Frozen registryAccess() {
            return client.bridge.server().registryAccess();
        }
    }

    /** The client's level: client-side, in the overworld. */
    /** What asks the world to be drawn anew is let go: Horizon draws the world, and sees its changes itself. */
    static class StandInExtractor extends net.minecraft.client.renderer.extract.LevelExtractor {
        @SuppressWarnings("unused")
        private StandInExtractor() {
            super(null, null, null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public void allChanged() {
        }

        @Override
        public void blockChanged(net.minecraft.core.BlockPos pos, int flags) {
        }

        @Override
        public void setBlocksDirty(int x0, int y0, int z0, int x1, int y1, int z1) {
        }

        @Override
        public void setBlockDirty(net.minecraft.core.BlockPos pos, net.minecraft.world.level.block.state.BlockState from,
                net.minecraft.world.level.block.state.BlockState to) {
        }

        @Override
        public void setSectionDirtyWithNeighbors(int x, int y, int z) {
        }

        @Override
        public void setSectionRangeDirty(int x0, int y0, int z0, int x1, int y1, int z1) {
        }

        @Override
        public void setSectionDirty(int x, int y, int z) {
        }
    }

    /** The client level's chunks: the server side's. */
    static class StandInChunks extends net.minecraft.client.multiplayer.ClientChunkCache {
        ClientLevel of;

        @SuppressWarnings("unused")
        private StandInChunks() {
            super(null, 0);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public net.minecraft.world.level.chunk.LevelChunk getChunk(int x, int z,
                net.minecraft.world.level.chunk.status.ChunkStatus status, boolean load) {
            // A client never loads a chunk by asking for it.
            return of.hasChunk(x, z) && of.getChunk(x, z, status, false) instanceof net.minecraft.world.level.chunk.LevelChunk chunk
                    ? chunk : null;
        }

        @Override
        public boolean hasChunk(int x, int z) {
            return of.hasChunk(x, z);
        }

        @Override
        public net.minecraft.world.level.BlockGetter getLevel() {
            return of;
        }

        @Override
        public net.minecraft.world.level.lighting.LevelLightEngine getLightEngine() {
            Level server = StandInLevel.server();
            return server == null ? null : server.getLightEngine();
        }

        @Override
        public void tick(java.util.function.BooleanSupplier time, boolean chunks) {
        }

        @Override
        public String gatherStats() {
            return "";
        }

        @Override
        public int getLoadedChunksCount() {
            return 0;
        }
    }

    static class StandInLevel extends ClientLevel {
        @SuppressWarnings("unused")
        private StandInLevel() {
            super(null, null, null, null, 0, 0, null, false, 0, 0);
            throw new AssertionError("allocated, never constructed");
        }

        /**
         * The creatures whose world drawing is being recorded ({@link BridgeModels}), as the
         * client's entity list: mods that draw from the level's render events walk it.
         */
        static volatile Iterable<net.minecraft.world.entity.Entity> rendering = java.util.List.of();

        @Override
        public Iterable<net.minecraft.world.entity.Entity> entitiesForRendering() {
            return rendering;
        }

        /** The biome's colour at the place itself: Minecraft blends neighbours, for its own block drawing. */
        @Override
        public int getBlockTint(net.minecraft.core.BlockPos pos, net.minecraft.world.level.ColorResolver color) {
            return color.getColor(getBiome(pos).value(), pos.getX(), pos.getZ());
        }

        private static final net.minecraft.world.TickRateManager NORMAL_TICKS = new net.minecraft.world.TickRateManager();

        /** The server world's tick rate (frozen or not), or the normal one where it keeps none. */
        @Override
        public net.minecraft.world.TickRateManager tickRateManager() {
            Level server = server();
            var ticks = server == null ? null : server.tickRateManager();
            return ticks == null ? NORMAL_TICKS : ticks;
        }

        @Override
        public net.minecraft.world.damagesource.DamageSources damageSources() {
            Level server = server();
            return server == null ? null : server.damageSources();
        }

        @Override
        public RegistryAccess registryAccess() {
            BridgeServer server = BridgeServer.current();
            return server == null ? null : server.registryAccess();
        }

        /**
         * The server side's world where the local player is: in singleplayer the client's world
         * mirrors it, so what client code reads (a menu's block entity, the blocks around) is read
         * from it.
         */
        private static Level server() {
            if (net.minecraft.client.Minecraft.getInstance() instanceof StandInMinecraft m && m.client.serverPlayer != null) {
                return m.client.serverPlayer.level();
            }
            BridgeServer server = BridgeServer.current(); // the overworld until there is a player
            return server == null ? null : server.overworld();
        }

        @Override
        public net.minecraft.world.Difficulty getDifficulty() {
            Level server = server();
            return server == null ? net.minecraft.world.Difficulty.NORMAL : server.getDifficulty();
        }

        @Override
        public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
            Level server = server();
            return server == null ? net.minecraft.world.flag.FeatureFlags.VANILLA_SET : server.enabledFeatures();
        }

        @Override
        public ResourceKey<Level> dimension() {
            Level server = server();
            return server == null ? Level.OVERWORLD : server.dimension();
        }

        @Override
        public net.minecraft.core.Holder<net.minecraft.world.level.dimension.DimensionType> dimensionTypeRegistration() {
            Level server = server();
            return server == null ? null : server.dimensionTypeRegistration();
        }

        @Override
        public net.minecraft.world.level.dimension.DimensionType dimensionType() {
            Level server = server();
            return server == null ? null : server.dimensionType();
        }

        @Override
        public net.minecraft.world.attribute.EnvironmentAttributeSystem environmentAttributes() {
            return server() instanceof net.minecraft.server.level.ServerLevel server ? server.environmentAttributes() : null;
        }

        private net.minecraft.client.ClientClockManager clocks;
        private long clocksAt;

        /** The client's clocks, brought to the server's once a tick as its time packet would. */
        @Override
        public net.minecraft.client.ClientClockManager clockManager() {
            if (server() instanceof net.minecraft.server.level.ServerLevel server
                    && (clocks == null || clocksAt != server.getGameTime())) {
                clocks = clocks == null ? new net.minecraft.client.ClientClockManager() : clocks;
                clocksAt = server.getGameTime();
                var states = new java.util.HashMap<net.minecraft.core.Holder<net.minecraft.world.clock.WorldClock>,
                        net.minecraft.world.clock.ClockNetworkState>();
                registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.WORLD_CLOCK).listElements().forEach(clock ->
                        states.put(clock, server.clockManager().getInstance(clock).packNetworkState(server.getServer())));
                clocks.handleUpdates(clocksAt, states);
            }
            return clocks;
        }

        /** The server's entities stand for the client's, but the local player is the client's own. */
        @Override
        protected net.minecraft.world.level.entity.LevelEntityGetter<net.minecraft.world.entity.Entity> getEntities() {
            return server() instanceof BridgeLevel server ? server.getEntities()
                    : new net.minecraft.world.level.entity.LevelEntityGetterAdapter<>(new net.minecraft.world.level.entity.EntityLookup<>(), null);
        }

        @Override
        public net.minecraft.world.entity.Entity getEntity(int id) {
            var local = net.minecraft.client.Minecraft.getInstance().player;
            var mirror = Mirrors.byId(id);
            return local != null && local.getId() == id ? local : mirror != null ? mirror : getEntities().get(id);
        }

        // What the mods' client side shows and sounds goes to the player as the server's own does.

        @Override
        public void addParticle(net.minecraft.core.particles.ParticleOptions particle, boolean overrideLimiter, boolean alwaysShow,
                double x, double y, double z, double dx, double dy, double dz) {
            if (server() instanceof net.minecraft.server.level.ServerLevel server) {
                server.sendParticles(particle, x, y, z, 0, dx, dy, dz, 1);
            }
        }

        @Override
        public void addParticle(net.minecraft.core.particles.ParticleOptions particle, double x, double y, double z, double dx, double dy, double dz) {
            addParticle(particle, false, false, x, y, z, dx, dy, dz);
        }

        @Override
        public void addAlwaysVisibleParticle(net.minecraft.core.particles.ParticleOptions particle, double x, double y, double z, double dx, double dy, double dz) {
            addParticle(particle, true, true, x, y, z, dx, dy, dz);
        }

        @Override
        public void addAlwaysVisibleParticle(net.minecraft.core.particles.ParticleOptions particle, boolean overrideLimiter,
                double x, double y, double z, double dx, double dy, double dz) {
            addParticle(particle, overrideLimiter, true, x, y, z, dx, dy, dz);
        }

        @Override
        public void playLocalSound(double x, double y, double z, net.minecraft.sounds.SoundEvent sound, net.minecraft.sounds.SoundSource source,
                float volume, float pitch, boolean delay) {
            if (!quiet && server() instanceof net.minecraft.server.level.ServerLevel server) {
                server.playSound(null, x, y, z, sound, source, volume, pitch);
            }
        }

        // shortcut: other players are left out, add them when a server with several is played on
        @Override
        public java.util.List<net.minecraft.client.player.AbstractClientPlayer> players() {
            var local = net.minecraft.client.Minecraft.getInstance().player;
            return local == null ? java.util.List.of() : java.util.List.of(local);
        }

        @Override
        public net.minecraft.world.level.biome.BiomeManager getBiomeManager() {
            Level server = server();
            return server == null ? null : server.getBiomeManager();
        }

        @Override
        public net.minecraft.world.level.chunk.ChunkAccess getChunk(int x, int z,
                net.minecraft.world.level.chunk.status.ChunkStatus status, boolean load) {
            Level server = server();
            return server == null ? null : server.getChunk(x, z, status, load);
        }

        @Override
        public boolean hasChunk(int x, int z) {
            Level server = server();
            return server != null && server.hasChunk(x, z);
        }

        @Override
        public long getGameTime() {
            Level server = server();
            return server == null ? 0 : server.getGameTime();
        }

        @Override
        public float getRainLevel(float partialTick) {
            Level server = server();
            return server == null ? 0 : server.getRainLevel(partialTick);
        }

        @Override
        public float getThunderLevel(float partialTick) {
            Level server = server();
            return server == null ? 0 : server.getThunderLevel(partialTick);
        }

        @Override
        public net.minecraft.world.level.block.state.BlockState getBlockState(net.minecraft.core.BlockPos pos) {
            Level server = server();
            return server == null ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState() : server.getBlockState(pos);
        }

        @Override
        public net.minecraft.world.level.material.FluidState getFluidState(net.minecraft.core.BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        /**
         * The client's own copy of the server's block entity there, as a client keeps one: made
         * from the server's {@code getUpdateTag} (what a chunk carries), in this client level, and
         * refreshed from its update packet when the server announces a block update
         * ({@link #blockUpdated}). Client code that checks it is on the client (a menu updating
         * its screen) sees it as on Java; data the mod never sends the client is not there.
         */
        @Override
        public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(net.minecraft.core.BlockPos pos) {
            Level server = server();
            if (server == null) {
                return null;
            }
            var real = server.getBlockEntity(pos);
            synchronized (COPIES) {
                if (real == null || real instanceof Storages.Far) {
                    COPIES.remove(pos);
                    return real;
                }
                var entry = COPIES.get(pos);
                if (entry == null || entry[0] != real) {
                    var copy = copyOf(real);
                    if (copy == null) {
                        return real;
                    }
                    entry = new net.minecraft.world.level.block.entity.BlockEntity[] {real, copy};
                    COPIES.put(pos.immutable(), entry);
                } else if (entry[1].getBlockState() != real.getBlockState()) {
                    entry[1].setBlockState(real.getBlockState());
                }
                return entry[1];
            }
        }

        /** Copies by position: the server's block entity each was made from, and the copy. */
        private static final java.util.Map<net.minecraft.core.BlockPos, net.minecraft.world.level.block.entity.BlockEntity[]> COPIES =
                new java.util.HashMap<>();

        private net.minecraft.world.level.block.entity.BlockEntity copyOf(net.minecraft.world.level.block.entity.BlockEntity real) {
            try {
                var copy = real.getType().create(real.getBlockPos().immutable(), real.getBlockState());
                if (copy == null) {
                    return null;
                }
                copy.setLevel(this);
                COPIES.put(real.getBlockPos().immutable(), new net.minecraft.world.level.block.entity.BlockEntity[] {real, copy}); // reading its data, it may ask for itself
                load(copy, real.getUpdateTag(registryAccess()));
                return copy;
            } catch (RuntimeException | LinkageError e) {
                System.err.println("Copperbrew: no client copy of " + real + ": " + e);
                return null;
            }
        }

        private void load(net.minecraft.world.level.block.entity.BlockEntity copy, net.minecraft.nbt.CompoundTag tag) {
            try (var reporter = new net.minecraft.util.ProblemReporter.ScopedCollector(com.mojang.logging.LogUtils.getLogger())) {
                copy.loadWithComponents(net.minecraft.world.level.storage.TagValueInput.create(reporter, registryAccess(), tag));
            }
        }

        /** The server announced a block update there: a copy takes the block entity's update packet, as a client does. */
        static void blockUpdated(Level level, net.minecraft.core.BlockPos pos) {
            if (!(net.minecraft.client.Minecraft.getInstance() instanceof StandInMinecraft m) || m.level == null || server() != level) {
                return;
            }
            net.minecraft.world.level.block.entity.BlockEntity[] entry;
            synchronized (COPIES) {
                entry = COPIES.get(pos);
            }
            if (entry == null) {
                return;
            }
            try {
                if (level.getBlockEntity(pos) != entry[0]) {
                    return; // A new block entity: copied afresh when next asked for.
                }
                if (entry[0].getUpdatePacket() instanceof net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket packet
                        && m.level instanceof StandInLevel client) {
                    client.load(entry[1], packet.getTag());
                }
            } catch (RuntimeException | LinkageError e) {
                System.err.println("Copperbrew: client copy of " + entry[0] + " not updated: " + e);
            }
        }

        /**
         * The recipes a client has (ClientRecipeContainer): only what the server sends a client,
         * the item property sets and stonecutter recipes, made once from the server's recipes. Mods
         * that need more on the client send it themselves, as on Java.
         */
        @Override
        public net.minecraft.world.item.crafting.RecipeAccess recipeAccess() {
            if (recipes == null && net.minecraft.client.Minecraft.getInstance() instanceof StandInMinecraft m) {
                var manager = m.client.bridge.server().getRecipeManager();
                recipes = new net.minecraft.client.multiplayer.ClientRecipeContainer(
                        manager.getSynchronizedItemProperties(), manager.getSynchronizedStonecutterRecipes());
            }
            return recipes;
        }

        private net.minecraft.client.multiplayer.ClientRecipeContainer recipes;

        /** A client copy's changes stay on the client, as a client's do. */
        @Override
        public void blockEntityChanged(net.minecraft.core.BlockPos pos) {
        }

        @Override
        public void updateNeighbourForOutputSignal(net.minecraft.core.BlockPos pos, net.minecraft.world.level.block.Block block) {
        }
    }

    /** The local player, as the client side sees it. */
    /**
     * The client's game mode, for menus: a slot click or a menu button runs on the server side's
     * open menu at once, as the server's handling of the click packet would, and the menu's
     * changes come back as the usual slot packets.
     */
    static class StandInGameMode extends net.minecraft.client.multiplayer.MultiPlayerGameMode {
        BridgeClient client;

        @SuppressWarnings("unused")
        StandInGameMode() {
            super(null, null);
        }

        private net.minecraft.world.inventory.AbstractContainerMenu serverMenu(int containerId) {
            BridgePlayer server = client.serverPlayer;
            return server != null && server.containerMenu != null && server.containerMenu.containerId == containerId
                    ? server.containerMenu : null;
        }

        @Override
        public void handleContainerInput(int containerId, int slot, int button,
                net.minecraft.world.inventory.ContainerInput input, Player player) {
            var menu = serverMenu(containerId);
            if (menu == null) {
                return;
            }
            BridgePlayer server = client.serverPlayer;
            if (Boolean.getBoolean("copperbrew.debug.use")) {
                var carried = menu.getCarried();
                String accepts = slot >= 0 && slot < menu.slots.size()
                        ? menu.slots.get(slot).getClass().getName() + " mayPlace=" + menu.slots.get(slot).mayPlace(carried)
                                + " holds=" + menu.slots.get(slot).getItem()
                        : "outside";
                System.err.println("Copperbrew click: slot " + slot + " button " + button + " " + input
                        + " carried " + carried + " client carried " + player.containerMenu.getCarried() + " " + accepts);
            }
            menu.suppressRemoteUpdates();
            menu.clicked(slot, button, input, server);
            if (Boolean.getBoolean("copperbrew.debug.use")) {
                System.err.println("Copperbrew click: now carrying " + menu.getCarried());
            }
            menu.resumeRemoteUpdates();
            menu.broadcastFullState();
            client.deliverToClient();
        }

        @Override
        public void handleInventoryButtonClick(int containerId, int buttonId) {
            var menu = serverMenu(containerId);
            if (menu != null && menu.clickMenuButton(client.serverPlayer, buttonId)) {
                menu.broadcastChanges();
                client.deliverToClient();
            }
        }

        @Override
        public net.minecraft.world.level.GameType getPlayerMode() {
            BridgePlayer server = client.serverPlayer;
            return server != null && server.isSpectator() ? net.minecraft.world.level.GameType.SPECTATOR
                    : server != null && server.isCreative() ? net.minecraft.world.level.GameType.CREATIVE
                    : net.minecraft.world.level.GameType.SURVIVAL;
        }
    }

    static class StandInPlayer extends LocalPlayer {
        BridgeClient client;

        private StandInPlayer(BridgeClient client) {
            super(client.minecraft, client.clientLevel, client.listener, new net.minecraft.stats.StatsCounter(),
                    new net.minecraft.client.ClientRecipeBook(), net.minecraft.world.entity.player.Input.EMPTY, false,
                    net.minecraft.client.multiplayer.chat.ChatAbilities.NO_RESTRICTIONS, new net.minecraft.client.player.ItemActivation());
            this.client = client;
        }

        /** The server side's permissions (an item's tooltip asks them), none until it has some. */
        @Override
        public net.minecraft.server.permissions.PermissionSet permissions() {
            BridgePlayer server = client == null ? null : client.serverPlayer;
            net.minecraft.server.permissions.PermissionSet set = null;
            try {
                set = server == null ? null : server.permissions();
            } catch (RuntimeException e) {
                // The server side could not tell (its operator list is Horizon's): none.
            }
            return set != null ? set : net.minecraft.server.permissions.PermissionSet.NO_PERMISSIONS;
        }

        @Override
        public Component getName() {
            return Component.literal(getGameProfile().name());
        }

        @Override
        public boolean isShiftKeyDown() {
            return client != null && client.serverPlayer.isShiftKeyDown();
        }

        @Override
        public boolean isCreative() {
            return client != null && client.serverPlayer.isCreative();
        }

        @Override
        public boolean isSpectator() {
            return false;
        }

        /** What a mod's code on the window's side tells the player reaches them as the server side's does. */
        @Override
        public void sendOverlayMessage(Component message) {
            client.serverPlayer.sendOverlayMessage(message);
        }

        @Override
        public void sendSystemMessage(Component message) {
            client.serverPlayer.sendSystemMessage(message);
        }

        @Override
        public boolean isAlive() {
            return true;
        }

        @Override
        public float getHealth() {
            return client == null ? getMaxHealth() : client.serverPlayer.getHealth();
        }

        @Override
        public void closeContainer() {
            client.toServer.add(new ServerboundContainerClosePacket(containerMenu == null ? 0 : containerMenu.containerId));
            client.gui.setScreen(null);
        }
    }
}
