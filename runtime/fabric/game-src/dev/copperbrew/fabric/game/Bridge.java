package dev.copperbrew.fabric.game;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

/**
 * The Java end of the Horizon bridge: Horizon's Copperbrew mod sends the moments a mod's block or
 * item takes part in (placed, used), and this runs the mod's own method for it against a
 * {@link BridgeLevel}, whose block reads and writes come back to Horizon as questions before the
 * answer.
 *
 * <p>One JSON object a line. Horizon writes requests to stdin: {@code {"op":"placed","pos":[x,y,z],
 * "state":"waystones:waystone[...]","item":"waystones:waystone","count":1}}. This writes to stdout,
 * each line starting with {@link #MARK} so the game's own printing never mixes in: questions
 * ({@code {"q":"get","pos":[...]}}, answered {@code {"state":"..."}}; {@code {"q":"set","pos":[...],
 * "state":"...","flags":3}}, answered {@code {"ok":true}}), then {@code {"done":true,...}} with the
 * result, what the mod's code did, and the exception it threw, if any.
 */
public final class Bridge {
    public static final String MARK = "\u0001cb ";
    private static final Gson GSON = new Gson();

    /**
     * A helper process: it serves only world generation (features, mod terrain, structures,
     * biomes) beside the main one, saves nothing, and hands the block entities it made back.
     */
    static final boolean HELPER = Boolean.getBoolean("copperbrew.bridge.helper");

    private final BufferedReader in;
    private final PrintStream out;
    private final BridgeLevel level;
    private final BridgeServer server;
    private final List<String> notes = new ArrayList<>();
    private final JsonArray toPlayers = new JsonArray();
    private final java.util.Map<java.util.UUID, BridgePlayer> players = new java.util.HashMap<>();
    private BridgeClient client;
    private final List<String> problems = new ArrayList<>();

    private Bridge(InputStream in, PrintStream out) throws Exception {
        this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        this.out = out;
        var lookup = HorizonExport.bindComponents(new ArrayList<>());
        String folder = System.getProperty("copperbrew.bridge.data",
                System.getProperty("copperbrew.gameDir", ".") + "/copperbrew-bridge");
        this.server = BridgeServer.create(this, java.nio.file.Path.of(folder), lookup);
        this.level = (BridgeLevel) server.overworld();
        if (serverCreated != null) {
            serverCreated.accept(server);
        }
    }

    /**
     * Told the bridge's server once it exists: a loader front end records it where the mods look
     * for the running server (NeoForge's {@code ServerLifecycleHooks.getCurrentServer()}).
     */
    public static java.util.function.Consumer<net.minecraft.server.MinecraftServer> serverCreated;

    /** Serves Horizon until stdin closes. */
    /** Run once the game has started, before the first request: what else an engine can let go of. */
    public static Runnable settled = () -> {
    };

    public static void serve(InputStream in, PrintStream out) throws Exception {
        Bridge bridge = new Bridge(in, out);
        // The assets' index (mods' screens measure their sprites from it) is built in the
        // background, not on the first frame of the first screen opened.
        if (!HELPER) {
            Thread prepare = new Thread(() -> BridgeResources.prepare("assets"), "copperbrew-assets-index");
            prepare.setDaemon(true);
            prepare.setPriority(Thread.MIN_PRIORITY);
            prepare.start();
        }
        bridge.serving = Thread.currentThread();
        if (bridge.server != null) {
            BridgeServer.runs(bridge.server);
        }
        settled.run();
        Sides.begin();
        tidy();
        bridge.send(object("ready", true));
        String line;
        while ((line = bridge.in.readLine()) != null) {
            if (!line.isBlank()) {
                bridge.handle(JsonParser.parseString(line).getAsJsonObject());
            }
        }
    }

    /**
     * Starting leaves gigabytes nothing uses, which Java gives back only after a full collection; Java 8 leaves
     * out one asked for while any thread is in native code that holds an array, and says nothing.
     */
    static void tidy() {
        long before = collections();
        for (int i = 0; i < 100 && collections() == before; i++) {
            System.gc();
            try {
                Thread.sleep(i == 0 ? 0 : 20);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static long collections() {
        long count = 0;
        for (java.lang.management.GarbageCollectorMXBean each : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            count += each.getName().contains("Old") ? each.getCollectionCount() : 0;
        }
        return count;
    }

    /** What the client side does, all else is the server's. */
    private static final java.util.Set<String> CLIENT_OPS = new java.util.HashSet<>(
            java.util.Arrays.asList("render", "input", "predict_use", "item_layers", "held"));

    private int requests;

    /** Tells one request's time from the next's. */
    int requests() {
        return requests;
    }

    private void handle(JsonObject request) {
        requests++;
        if (!request.has("op")) {
            System.err.println("[copperbrew] answer nobody waits for: " + request);
            return;
        }
        notes.clear();
        problems.clear();
        while (!toPlayers.isEmpty()) {
            toPlayers.remove(0);
        }
        JsonObject done = object("done", true);
        if (level != null) {
            level.forgetSections();
            BridgeLevel.forgetOthers();
        }
        try {
            String op = request.get("op").getAsString();
            Sides.client(CLIENT_OPS.contains(op));
            if (PLAYER_BLOCK_OPS.contains(op)) {
                // A player's action on a block: in the player's dimension (the Overworld if unsaid).
                BridgeDimensions.enter(request.has("dim") && !request.get("dim").isJsonNull() ? request.get("dim").getAsString() : null,
                        BridgeLevel.seed);
            }
            switch (op) {
                case "placed" -> placed(request, done);
                case "use" -> use(request, done);
                case "use_item" -> useItem(request, done);
                case "click" -> click(request, done);
                case "item" -> item(request, done);
                case "bonemeal_target" -> bonemealTarget(request, done);
                case "bonemeal_success" -> bonemealSuccess(request, done);
                case "bonemeal" -> bonemeal(request, done);
                case "feature" -> feature(request, done);
                case "chunk" -> BridgeDimensions.chunk(request, done, level);
                case "structure" -> BridgeDimensions.structure(request, done);
                case "piece" -> piece(request, done);
                case "creatures" -> creatures(request, done);
                case "server_end" -> {
                    // Every level has ticked: the end of the server's tick.
                    quiet = true;
                    try {
                        BridgeTicks.serverEnd(server);
                    } finally {
                        quiet = false;
                    }
                }
                case "portal" -> portal(request, done);
                case "biomes" -> BridgeDimensions.biomes(request, done);
                case "world" -> {
                    // A world opened: the mods' data and block entities follow its folder.
                    java.nio.file.Path folder = java.nio.file.Path.of(request.get("dir").getAsString());
                    if (worldOpened) {
                        BridgeLives.stopping();
                        announced.clear();
                    }
                    worldOpened = true;
                    if (!HELPER) {
                        ChunkData.save(level.dataFolder());
                    }
                    ChunkData.open(folder);
                    server.openWorld(folder);
                    if (!HELPER) {
                        level.openWorld(folder);
                        BridgeNetworking.get().offerStorages();
                    }
                    server.announceStarted();
                    notes.add("mods' data kept in " + folder);
                }
                case "will_destroy" -> {
                    // A player starts breaking the block (ServerPlayerGameMode.destroyBlock):
                    // the block's own playerWillDestroy, as a double block removes its other half.
                    BlockPos pos = pos(request.getAsJsonArray("pos"));
                    BlockState state = parse(request.get("state").getAsString());
                    BridgePlayer breaker = player(request);
                    if (breaker != null) {
                        state.getBlock().playerWillDestroy(level, pos, state, breaker);
                    }
                }
                case "shape" -> {
                    BlockPos pos = pos(request.getAsJsonArray("pos"));
                    BlockState state = parse(request.get("state").getAsString());
                    var direction = net.minecraft.core.Direction.byName(request.get("direction").getAsString());
                    BlockPos neighbourPos = pos(request.getAsJsonArray("neighbour_pos"));
                    BlockState neighbour = parse(request.get("neighbour").getAsString());
                    level.already(neighbourPos, neighbour);
                    BlockState updated = state.updateShape(level, level, pos, direction, neighbourPos, neighbour, random);
                    done.addProperty("state", BlockStateParser.serialize(updated));
                }
                case "neighbor" -> {
                    BlockPos pos = pos(request.getAsJsonArray("pos"));
                    BlockState state = parse(request.get("state").getAsString());
                    net.minecraft.world.level.block.Block changed = BuiltInRegistries.BLOCK.getValue(
                            net.minecraft.resources.Identifier.parse(request.get("changed").getAsString()));
                    level.changedBeside(pos);
                    state.handleNeighborChanged(level, pos, changed, null, request.get("moved").getAsBoolean());
                }
                case "rules" -> {
                    // The world's game rules, as Horizon has them (vanilla's and mods' own).
                    var rules = level.getGameRules();
                    for (var e : request.getAsJsonObject("rules").entrySet()) {
                        var rule = BuiltInRegistries.GAME_RULE.getValue(net.minecraft.resources.Identifier.parse(e.getKey()));
                        if (rule != null) {
                            setRule(rules, rule, e.getValue().getAsString());
                        }
                    }
                }
                case "storage" -> Storages.answer(level, request, done);
                case "commands" -> BridgeCommands.list(server, done);
                case "command" -> BridgeCommands.run(server, level, player(request), request, done);
                case "ping" -> done.addProperty("pong", true);
                case "adopt" -> level.adoptBlockEntities(request.getAsJsonArray("block_entities"));
                case "save" -> { }
                case "tick" -> {
                    if (client != null) {
                        client.deliverToServer();
                    }
                }
                case "render" -> render(request, done);
                case "craft" -> BridgeRecipeData.craft(server, level, request, done);
                case "died" -> BridgeLives.died(level, player(request), request, done);
                case "item_layers" -> itemLayers(request, done);
                case "held" -> done.add("arms", BridgeModels.arms(stack(request), request.get("off").getAsBoolean()));
                case "predict_use" -> {
                    if (client != null) {
                        client.predictUse(request, done);
                    }
                }
                case "input" -> done.addProperty("used", client != null && client.input(request));
                default -> throw new IllegalArgumentException("unknown op " + op);
            }
            if (client != null) {
                client.deliverToClient();
            }
        } catch (Throwable e) {
            done.addProperty("error", e.toString());
            done.addProperty("trace", trace(e));
        }
        if (client != null) {
            JsonObject screen = new JsonObject();
            var open = client.screen();
            screen.addProperty("open", open != null);
            screen.addProperty("changed", client.takeScreenChanged());
            if (open != null) {
                screen.addProperty("class", open.getClass().getName());
            }
            done.add("screen", screen);
            done.addProperty("pending", client.pendingForServer());
        }
        // A frame or the player's input on a screen is the game window's: kept short, so the
        // world's own requests do the sending and saving below.
        String requestOp = request.get("op").getAsString();
        boolean windowCall = "render".equals(requestOp) || "input".equals(requestOp);
        try {
            if (!windowCall) level.sendVanillaBlockEntities(this);
        } catch (RuntimeException e) {
            problems.add("vanilla block data not sent: " + e);
        }
        if (!problems.isEmpty()) {
            JsonArray p = new JsonArray();
            problems.forEach(p::add);
            done.add("problems", p);
        }
        if (HELPER) {
            var made = level.takeBlockEntities();
            if (!made.isEmpty()) {
                done.add("adopt", made);
            }
        }
        try {
            if (!HELPER && "save".equals(request.get("op").getAsString())) {
                ChunkData.save(level.dataFolder());
            }
            if (!windowCall && (System.nanoTime() - lastBlockEntitySave > 5_000_000_000L || "save".equals(request.get("op").getAsString()))) {
                server.save(); // some mods' data always counts as changed
                level.saveBlockEntities();
                if (!HELPER) {
                    for (BridgePlayer player : players.values()) {
                        player.saveData(level.dataFolder());
                    }
                }
                lastBlockEntitySave = System.nanoTime();
            }
        } catch (RuntimeException | java.io.IOException e) {
            done.addProperty("save_error", e.toString());
        }

        boolean blocksOnly = BLOCKS_ONLY.contains(requestOp);
        if (!blocksOnly) {
            players.values().forEach(BridgePlayer::reportVitals);
        }
        JsonArray notesOut = new JsonArray();
        notes.forEach(notesOut::add);
        done.add("notes", notesOut);
        lights.wanted(done);
        done.add("players", settled());
        // What the mods did to players' inventories (a menu took or gave items), for Horizon's.
        JsonObject inventories = new JsonObject();
        for (BridgePlayer p : blocksOnly ? List.<BridgePlayer>of() : players.values()) {
            JsonArray changes = p.inventoryChanges();
            if (!changes.isEmpty()) {
                inventories.add(p.getUUID().toString(), changes);
            }
        }
        if (!inventories.isEmpty()) {
            done.add("inventories", inventories);
        }
        send(done);
    }

    /** A block item placed its block: the block's {@code setPlacedBy}, as {@code BlockItem.place} calls it. */
    private void placed(JsonObject request, JsonObject done) {
        BlockPos pos = pos(request.getAsJsonArray("pos"));
        BlockState state = parse(request.get("state").getAsString());
        ItemStack stack = stack(request);
        if (state.hasBlockEntity()) {
            level.getBlockEntity(pos); // made now, as the chunk makes it when the block is set, so it ticks
        }
        state.getBlock().setPlacedBy(level, pos, state, player(request), stack);
        done.addProperty("state", BlockStateParser.serialize(level.getBlockState(pos)));
    }

    /** A frame of the open screen: {@code {"size":[w,h],"mouse":[x,y],"delta":d}}, answered with its draw ops. */
    private void render(JsonObject request, JsonObject done) throws ReflectiveOperationException {
        if (client == null) {
            done.add("draw", new JsonArray());
            return;
        }
        JsonArray size = request.getAsJsonArray("size");
        JsonArray mouse = request.getAsJsonArray("mouse");
        // The screen ticks as often as the game did since the last frame (20 times a second).
        int ticks = request.has("ticks") ? Math.min(request.get("ticks").getAsInt(), 20)
                : request.has("tick") && request.get("tick").getAsBoolean() ? 1 : 0;
        for (int i = 0; i < ticks; i++) {
            client.tick();
        }
        done.add("draw", client.render(size.get(0).getAsInt(), size.get(1).getAsInt(),
                mouse.get(0).getAsInt(), mouse.get(1).getAsInt(),
                request.has("delta") ? request.get("delta").getAsFloat() : 0f));
    }

    /** A player used the block with an empty hand: the block's {@code useWithoutItem}. */
    private void use(JsonObject request, JsonObject done) {
        BlockPos pos = pos(request.getAsJsonArray("pos"));
        BlockState state = parse(request.get("state").getAsString());
        BlockHitResult hit = hit(request, pos);
        if (client != null) {
            client.catchUp(request, player(request));
        }
        InteractionResult result = state.useWithoutItem(level, player(request), hit);
        done.addProperty("result", resultName(result));
        if (DEBUG_USE) {
            note("use (" + (request.has("side") ? request.get("side").getAsString() : "?") + ") " + state + " at " + pos.toShortString() + ": " + done.get("result").getAsString()
                    + "; block entity " + level.getBlockEntity(pos) + savedText(level.getBlockEntity(pos)) + "; menu " + player(request).containerMenu);
        }
    }

    /** A block entity's saved data, shortened, for debug notes. */
    private String savedText(net.minecraft.world.level.block.entity.BlockEntity entity) {
        if (entity == null) {
            return "";
        }
        try {
            String text = entity.saveWithoutMetadata(level.registryAccess()).toString();
            return " " + (text.length() > 400 ? text.substring(0, 400) + "..." : text);
        } catch (RuntimeException e) {
            return " (not saved: " + e + ")";
        }
    }

    /**
     * A player used the block holding an item: the block's {@code useItemOn} with the player's own
     * stack in that hand, as {@code ServerPlayerGameMode.useItemOn} calls it (with a copy of the
     * stack and the sneak check before it). What the block does to the stack or the inventory goes
     * back to Horizon as inventory changes.
     */
    private void useItem(JsonObject request, JsonObject done) {
        BlockPos pos = pos(request.getAsJsonArray("pos"));
        BlockState state = parse(request.get("state").getAsString());
        BridgePlayer player = player(request);
        var hand = hand(request);
        if (client != null) {
            client.catchUp(request, player);
        }
        ItemStack stack = player.getItemInHand(hand);
        boolean skipBlock = player.isSecondaryUseActive()
                && !(player.getMainHandItem().isEmpty() && player.getOffhandItem().isEmpty());
        InteractionResult result = skipBlock ? InteractionResult.PASS
                : state.useItemOn(stack, level, player, hand, hit(request, pos));
        done.addProperty("result", resultName(result));
        if (DEBUG_USE) {
            note("use " + stack + " (" + hand + ", " + (request.has("side") ? request.get("side").getAsString() : "?") + ") on "
                    + state + " at " + pos.toShortString() + ": " + done.get("result").getAsString()
                    + "; now holding " + player.getItemInHand(hand));
        }
    }

    /**
     * A player clicks a block or an entity, vanilla's or a mod's, before the game acts on it: the
     * loaders' events hear it, and an answer other than pass is the click's. A clicked entity is
     * Horizon's, loaded from its saved data; what the mods change on it goes back.
     */
    private void click(JsonObject request, JsonObject done) {
        BridgePlayer player = player(request);
        var hand = hand(request);
        String kind = request.get("kind").getAsString();
        if (request.has("entity")) {
            JsonArray one = new JsonArray();
            one.add(request.get("entity"));
            BridgeCreatures.enter(java.util.List.of(player));
            BridgeNeighbours.load(level, one);
            try {
                var id = request.getAsJsonObject("entity").get("id").getAsInt();
                net.minecraft.world.entity.Entity entity = BridgeCreatures.twin(id);
                if (entity == null && !BridgeNeighbours.all().isEmpty()) {
                    entity = BridgeNeighbours.all().get(0);
                }
                if (entity instanceof net.minecraft.world.entity.LivingEntity living && kind.startsWith("item_")) {
                    // The held item's own code: used on a creature, or after its hit on one.
                    ItemStack held = player.getItemInHand(hand);
                    if ("item_hurt".equals(kind)) {
                        BridgeItems.hurt(held, living, player);
                    } else {
                        done.addProperty("result", resultName(held.interactLivingEntity(player, living, hand)));
                    }
                    done.add("entities", BridgeNeighbours.changes());
                } else if (entity != null) {
                    InteractionResult result = "attack_entity".equals(kind)
                            ? BridgeClicks.attackEntity(player, level, entity) : BridgeClicks.useEntity(player, level, hand, entity);
                    if (result == InteractionResult.PASS && !"attack_entity".equals(kind) && BridgeCreatures.twin(id) == entity) {
                        // The mod's own entity: what Player.interactOn does with it (its body in Horizon knows nothing of it).
                        result = entity.interact(player, hand, entity.position());
                        ItemStack held = player.getItemInHand(hand);
                        if (!result.consumesAction() && !held.isEmpty() && entity instanceof net.minecraft.world.entity.LivingEntity living) {
                            result = held.interactLivingEntity(player, living, hand);
                        }
                    }
                    done.addProperty("result", resultName(result));
                    done.add("entities", BridgeNeighbours.changes());
                }
            } finally {
                BridgeNeighbours.clear();
                BridgeCreatures.enter(java.util.List.of());
            }
            return;
        }
        if ("use_item".equals(kind)) {
            done.addProperty("result", resultName(BridgeClicks.useItem(player, level, hand)));
            return;
        }
        BlockPos pos = pos(request.getAsJsonArray("pos"));
        BlockHitResult hit = hit(request, pos);
        done.addProperty("result", resultName(switch (kind) {
            case "attack_block" -> BridgeClicks.attackBlock(player, level, pos, hit.getDirection());
            case "break_block" -> BridgeClicks.breakBlock(player, level, pos, level.getBlockState(pos));
            default -> BridgeClicks.useBlock(player, level, hand, hit);
        }));
    }

    /** An action of the item in the player's hand ({@link BridgeItems#act}), among Horizon's entities near them. */
    private void item(JsonObject request, JsonObject done) {
        BridgePlayer player = player(request);
        BridgeCreatures.enter(java.util.List.of(player));
        BridgeNeighbours.load(level, request.getAsJsonArray("entities"));
        try {
            BlockPos pos = request.has("pos") ? pos(request.getAsJsonArray("pos")) : player.blockPosition();
            if (client != null) {
                client.useItem(request.get("action").getAsString(), player, hand(request), hit(request, pos));
            }
            BridgeItems.act(request, done, player, level, hand(request), hit(request, pos));
            done.add("entities", BridgeNeighbours.changes());
        } finally {
            BridgeNeighbours.clear();
            BridgeCreatures.enter(java.util.List.of());
        }
        if (DEBUG_USE) {
            note("item " + request.get("action") + " by " + player.getItemInHand(hand(request)) + ": " + done.get("result"));
        }
    }

    static net.minecraft.world.InteractionHand hand(JsonObject request) {
        return request.has("hand") && "off".equals(request.get("hand").getAsString())
                ? net.minecraft.world.InteractionHand.OFF_HAND : net.minecraft.world.InteractionHand.MAIN_HAND;
    }

    /** Where the player clicked ({@code hit}, {@code face}, {@code inside}), or the top's centre. */
    static BlockHitResult hit(JsonObject request, BlockPos pos) {
        var point = net.minecraft.world.phys.Vec3.atCenterOf(pos);
        var face = net.minecraft.core.Direction.UP;
        if (request.has("hit") && request.get("hit").isJsonArray()) {
            JsonArray h = request.getAsJsonArray("hit");
            point = new net.minecraft.world.phys.Vec3(h.get(0).getAsDouble(), h.get(1).getAsDouble(), h.get(2).getAsDouble());
        }
        if (request.has("face") && request.get("face").isJsonArray()) {
            JsonArray f = request.getAsJsonArray("face");
            var normal = net.minecraft.core.Direction.getNearest(f.get(0).getAsInt(), f.get(1).getAsInt(), f.get(2).getAsInt(), null);
            if (normal != null) {
                face = normal;
            }
        }
        boolean inside = request.has("inside") && request.get("inside").getAsBoolean();
        return new BlockHitResult(point, face, pos, inside);
    }

    static String resultName(InteractionResult result) {
        if (result instanceof InteractionResult.Success success) {
            return switch (success.swingSource()) {
                case SERVER_ONLY -> "success_server";
                case NONE -> "consume";
                default -> "success";
            };
        }
        return result instanceof InteractionResult.Fail ? "fail"
                : result instanceof InteractionResult.Pass ? "pass" : "try_empty_hand";
    }

    /** Requests about a block a player acts on, which carry the player's dimension. */
    /** Requests about blocks alone, many a tick: what became of the players is told with the next other one. */
    private static final java.util.Set<String> BLOCKS_ONLY = java.util.Set.of("shape", "neighbor", "feature", "piece", "chunk", "structure");

    private static final java.util.Set<String> PLAYER_BLOCK_OPS = java.util.Set.of("placed", "use", "use_item", "will_destroy", "click", "item", "storage", "command");

    static final boolean DEBUG_USE = System.getenv("COPPERBREW_DEBUG_USE") != null;

    /** Bone meal on a bridged block: may it grow ({@code BonemealableBlock.isValidBonemealTarget})? */
    private void bonemealTarget(JsonObject request, JsonObject done) {
        BlockPos pos = pos(request.getAsJsonArray("pos"));
        BlockState state = parse(request.get("state").getAsString());
        done.addProperty("valid", state.getBlock() instanceof net.minecraft.world.level.block.BonemealableBlock b
                && b.isValidBonemealTarget(level, pos, state, net.minecraft.world.level.block.BonemealSource.INTERACTION));
    }

    /** Bone meal on a bridged block that may grow: does it this time ({@code isBonemealSuccess})? */
    private void bonemealSuccess(JsonObject request, JsonObject done) {
        BlockPos pos = pos(request.getAsJsonArray("pos"));
        BlockState state = parse(request.get("state").getAsString());
        done.addProperty("success", state.getBlock() instanceof net.minecraft.world.level.block.BonemealableBlock b
                && b.isBonemealSuccess(level, random, pos, state, net.minecraft.world.level.block.BonemealSource.INTERACTION));
        note("bone meal on " + state + " at " + pos.toShortString() + ": " + done.get("success"));
    }

    /** Bone meal took on a bridged block: the block grows itself ({@code performBonemeal}). */
    private void bonemeal(JsonObject request, JsonObject done) {
        BlockPos pos = pos(request.getAsJsonArray("pos"));
        BlockState state = parse(request.get("state").getAsString());
        if (state.getBlock() instanceof net.minecraft.world.level.block.BonemealableBlock b) {
            b.performBonemeal(level, random, pos, state, net.minecraft.world.level.block.BonemealSource.INTERACTION);
        }
    }

    private final net.minecraft.util.RandomSource random = net.minecraft.util.RandomSource.create();

    /**
     * World generation: places the mod's feature {@code feature} (an entry of the data-defined
     * feature registry, read from the mods' own files) at {@code at}, by the feature's own code.
     * The level reads and writes through the world Horizon is generating; {@code seed} is drawn
     * from the random Horizon gave the placement.
     */
    private void feature(JsonObject request, JsonObject done) {
        var id = net.minecraft.resources.Identifier.parse(request.get("feature").getAsString());
        boolean placedFeature = request.has("placed") && request.get("placed").getAsBoolean();
        BridgeBiomes.apply();
        var feature = placedFeature ? null : HorizonExport.registries()
                .lookupOrThrow(net.minecraft.core.registries.Registries.FEATURE).getValue(id);
        var placed = placedFeature ? HorizonExport.registries()
                .lookupOrThrow(net.minecraft.core.registries.Registries.PLACED_FEATURE).getValue(id) : null;
        BridgeDimensions.enter(request.has("dim") && !request.get("dim").isJsonNull() ? request.get("dim").getAsString() : null,
                request.has("world_seed") && !request.get("world_seed").isJsonNull() ? request.get("world_seed").getAsLong() : 0L);
        var generator = BridgeDimensions.currentGenerator() != null ? BridgeDimensions.currentGenerator() : level.generator();
        if (feature == null && placed == null) {
            problems.add("no feature " + id);
            done.addProperty("placed", false);
            return;
        }
        var featureRandom = net.minecraft.util.RandomSource.create(request.get("seed").getAsLong());
        quiet = true;
        long started = System.nanoTime();
        int asked = asks;
        featureWrites = new JsonArray();
        try {
            BlockPos at = pos(request.getAsJsonArray("at"));
            BridgeRegion region = BridgeRegion.create(level, at, featureRandom);
            // A placed feature runs its placement too (a mod's own placement modifiers), from the
            // chunk's corner, as a biome's decoration does.
            done.addProperty("placed", placed != null ? new net.minecraft.world.level.levelgen.placement.FeaturePlacer(region, generator).placeWithBiomeCheck(placed, featureRandom, at)
                    : feature.place(region, generator, featureRandom, at));
            done.add("writes", featureWrites);
            done.addProperty("java_us", (System.nanoTime() - started) / 1000);
            done.addProperty("asks", asks - asked);
        } finally {
            quiet = false;
            featureWrites = null;
        }
    }

    /**
     * World generation: places the part of a mod's structure piece ({@code data}, saved by
     * {@code "structure"}) inside one chunk's box, by the piece's own code, around the start's
     * {@code pivot}; the writes come back with the answer, as a feature's do.
     */
    private void piece(JsonObject request, JsonObject done) {
        BridgeDimensions.enter(request.get("dim").getAsString(), request.get("world_seed").getAsLong());
        var generator = BridgeDimensions.currentGenerator();
        var structures = BridgeDimensions.currentStructures();
        var piece = BridgeDimensions.loadPiece(request.get("data").getAsString());
        JsonArray b = request.getAsJsonArray("box");
        var box = new net.minecraft.world.level.levelgen.structure.BoundingBox(b.get(0).getAsInt(), b.get(1).getAsInt(),
                b.get(2).getAsInt(), b.get(3).getAsInt(), b.get(4).getAsInt(), b.get(5).getAsInt());
        JsonArray c = request.getAsJsonArray("chunk");
        var chunkPos = new net.minecraft.world.level.ChunkPos(c.get(0).getAsInt(), c.get(1).getAsInt());
        BlockPos pivot = pos(request.getAsJsonArray("pivot"));
        var pieceRandom = net.minecraft.util.RandomSource.create(request.get("seed").getAsLong());
        quiet = true;
        long started = System.nanoTime();
        int asked = asks;
        featureWrites = new JsonArray();
        try {
            BridgeRegion region = BridgeRegion.create(level, chunkPos.getWorldPosition(), pieceRandom);
            piece.postProcess(region, structures, generator, pieceRandom, box, chunkPos, pivot);
            done.add("writes", featureWrites);
            done.addProperty("java_us", (System.nanoTime() - started) / 1000);
            done.addProperty("asks", asks - asked);
        } finally {
            quiet = false;
            featureWrites = null;
        }
    }

    /**
     * A server tick of the mods' creatures in one dimension ({@link BridgeCreatures#tick}), with
     * the dimension's players ({@code "players"}, as {@link #player} reads one).
     */
    /** The mods' blocks whose scheduled or random tick came, where the block still stands. */
    private void blockTicks(JsonObject request) {
        for (JsonElement e : request.getAsJsonArray("block_ticks")) {
            JsonObject tick = e.getAsJsonObject();
            try {
                BlockPos pos = pos(tick.getAsJsonArray("pos"));
                BlockState state = level.getBlockState(pos);
                if (!state.is(parse(tick.get("state").getAsString()).getBlock())) {
                    continue;
                }
                if (tick.get("random").getAsBoolean()) {
                    state.randomTick(level, pos, random);
                } else {
                    state.tick(level, pos, random);
                }
            } catch (RuntimeException | LinkageError failed) {
                problem(failed);
            }
        }
    }

    private void creatures(JsonObject request, JsonObject done) throws ReflectiveOperationException {
        String dim = request.get("dim").getAsString();
        BridgeDimensions.enter(dim, request.has("world_seed") ? request.get("world_seed").getAsLong() : BridgeLevel.seed);
        java.util.List<BridgePlayer> here = new java.util.ArrayList<>();
        if (request.has("players")) {
            for (JsonElement p : request.getAsJsonArray("players")) {
                if (!p.isJsonObject() || !p.getAsJsonObject().has("pos") || !p.getAsJsonObject().get("pos").isJsonArray()) {
                    continue; // dead, between screens: no body in the world
                }
                JsonObject wrapper = new JsonObject();
                wrapper.add("player", p);
                // The mods' client side follows the first player seen, so it is ready before the
                // player first uses a mod's block (whose menu it must receive).
                BridgePlayer player = player(wrapper, !HELPER && client == null);
                if (player != null) {
                    here.add(player);
                }
            }
        }
        if (request.has("spawn") && request.get("spawn").isJsonObject()) {
            JsonObject spawn = request.getAsJsonObject("spawn");
            BridgeServer.spawn = net.minecraft.world.level.storage.LevelData.RespawnData.of(
                    net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION,
                            Identifier.parse(spawn.get("dim").getAsString())),
                    pos(spawn.getAsJsonArray("pos")), spawn.get("yaw").getAsFloat(), spawn.get("pitch").getAsFloat());
        }
        if (request.has("difficulty")) {
            BridgeLevel.difficulty = net.minecraft.world.Difficulty.byId(request.get("difficulty").getAsInt());
        }
        quiet = true;
        long started = System.nanoTime();
        try {
            level.bridgeChunks().keep(dim, request.getAsJsonArray("changed"), request.getAsJsonArray("unloaded"));
            for (JsonElement chunk : request.getAsJsonArray("heightless")) {
                level.heightless(chunk.getAsJsonArray().get(0).getAsInt(), chunk.getAsJsonArray().get(1).getAsInt());
            }
            BridgeCreatures.enter(here);
            BridgeNeighbours.load(level, request.getAsJsonArray("entities"));
            BridgeNeighbours.tick(level);
            // The tick as Minecraft's server runs it: the server's tick around the levels', each
            // level's around its world, each player's around the player.
            boolean first = request.has("server_start") && request.get("server_start").getAsBoolean();
            if (first) {
                BridgeTicks.serverStart(server);
            }
            BridgeLives.loaded(level);
            BridgeTicks.levelStart(level);
            for (BridgePlayer p : here) {
                p.tickCount++;
                BridgeTicks.playerStart(p);
                p.getCooldowns().tick();
                p.touch(level);
                BridgeItems.carried(p, level);
            }
            blockTicks(request);
            if (client != null && here.contains(client.serverPlayer()) && request.has("keys")) {
                BridgeKeys.update(request.getAsJsonObject("keys"));
            }
            if (client != null && here.contains(client.serverPlayer())) {
                client.deliverToServer(); // Horizon's ask for it ("tick") waits as long as ticks run beside its own
            }
            BridgeCreatures.tick(this, level, request, done, here);
            var made = request.getAsJsonArray("made_block_entities");
            if (made != null) {
                java.util.List<BlockPos> at = new java.util.ArrayList<>();
                made.forEach(p -> at.add(pos(p.getAsJsonArray())));
                level.madeBlockEntities(at, here);
            }
            var drawn = level.tickBlockEntities(here);
            if (!drawn.isEmpty()) {
                done.add("drawn", drawn);
            }
            for (BridgePlayer p : here) {
                BridgeTicks.playerEnd(p);
                ImmersivePortals.tick(p, level);
            }
            ImmersivePortals.lit(level, request.getAsJsonArray("lit"));
            if (client != null && here.contains(client.serverPlayer()) && client.serverPlayer().level() == level) { // not just gone through one
                JsonArray portals = ImmersivePortals.near(client.serverPlayer());
                if (portals != null) {
                    done.add("portals", portals);
                }
            }
            BridgeTicks.levelEnd(level);
            if (client != null && here.contains(client.serverPlayer())) {
                Sides.client(true);
                boolean hud = request.has("hud") && request.get("hud").isJsonObject();
                if (hud) {
                    client.aim(request.getAsJsonObject("hud"));
                }
                BridgeTicks.client(net.minecraft.client.Minecraft.getInstance());
                if (hud) {
                    done.add("hud", client.hud(request.getAsJsonObject("hud").getAsJsonArray("size")));
                }
                Sides.client(false);
            }
            if (request.has("server_end") && request.get("server_end").getAsBoolean()) {
                BridgeTicks.serverEnd(server);
            }
            done.add("entities", BridgeNeighbours.changes());
        } finally {
            BridgeNeighbours.clear();
            BridgeCreatures.enter(java.util.List.of());
            if (System.nanoTime() - started > 300_000_000L) {
                System.err.println("Copperbrew: slow creature tick in " + dim + ": " + (System.nanoTime() - started) / 1_000_000 + " ms, "
                        + request.getAsJsonArray("changed").size() + " sections changed, " + request.getAsJsonArray("unloaded").size()
                        + " chunks unloaded, " + level.bridgeChunks());
            }
            level.bridgeChunks().release();
            quiet = false;
            done.addProperty("java_us", (System.nanoTime() - started) / 1000);
        }
    }

    /**
     * An entity stands in a portal block ({@code pos}, {@code state}) of {@code dim}, for
     * {@code waited} ticks: once the block's own code says it has waited long enough, the answer
     * says where it goes ({@code to: {dim, pos, yaw, pitch}}) and its portal cooldown.
     */
    private void portal(JsonObject request, JsonObject done) {
        String dim = request.get("dim").getAsString();
        BridgeDimensions.enter(dim, request.has("world_seed") && !request.get("world_seed").isJsonNull()
                ? request.get("world_seed").getAsLong() : BridgeLevel.seed);
        BlockState state = parse(request.get("state").getAsString());
        if (!(state.getBlock() instanceof net.minecraft.world.level.block.Portal portal)) {
            return;
        }
        JsonArray at = request.getAsJsonArray("pos");
        BlockPos pos = new BlockPos(at.get(0).getAsInt(), at.get(1).getAsInt(), at.get(2).getAsInt());
        net.minecraft.world.entity.Entity entity;
        if (request.has("player")) {
            BridgePlayer player = player(request, false);
            if (player == null) {
                return;
            }
            BridgeCreatures.enter(java.util.List.of(player));
            entity = player;
        } else {
            JsonArray one = new JsonArray();
            one.add(request.get("entity"));
            BridgeNeighbours.load(level, one);
            var loaded = BridgeNeighbours.all();
            if (loaded.isEmpty()) {
                return;
            }
            entity = loaded.get(0);
        }
        try {
            if (request.get("waited").getAsInt() < portal.getPortalTransitionTime(level, entity)) {
                return;
            }
            net.minecraft.world.level.portal.TeleportTransition transition;
            try {
                runsAgain = true;
                transition = portal.getPortalDestination(level, entity, pos);
            } catch (ChunkNotLoaded loading) {
                done.addProperty("retry", true);
                return;
            } finally {
                runsAgain = false;
            }
            if (transition == null) {
                return;
            }
            JsonObject to = new JsonObject();
            to.addProperty("dim", transition.newLevel().dimension().identifier().toString());
            JsonArray where = new JsonArray();
            where.add(transition.position().x);
            where.add(transition.position().y);
            where.add(transition.position().z);
            to.add("pos", where);
            to.addProperty("yaw", transition.yRot());
            to.addProperty("pitch", transition.xRot());
            done.add("to", to);
            done.addProperty("cooldown", entity.getDimensionChangingDelay());
        } finally {
            BridgeNeighbours.clear();
            BridgeCreatures.enter(java.util.List.of());
        }
    }

    /** Players the mods were told joined. */
    private boolean worldOpened;
    private final java.util.Set<java.util.UUID> announced = new java.util.HashSet<>();

    /** The player a request names ({@code "player":{"uuid","name","pos","sneaking","creative"}}), or null. */
    private BridgePlayer player(JsonObject request) {
        return player(request, true);
    }

    /** The player a request names; {@code withClient} also has the mods' client side follow them. */
    private BridgePlayer player(JsonObject request, boolean withClient) {
        JsonElement p = request.get("player");
        if (p == null || !p.isJsonObject()) {
            return null;
        }
        JsonObject o = p.getAsJsonObject();
        java.util.UUID uuid = java.util.UUID.fromString(o.get("uuid").getAsString());
        BridgePlayer player = players.computeIfAbsent(uuid, u -> {
            BridgePlayer made = BridgePlayer.create(this, server, level, u,
                    o.has("name") ? o.get("name").getAsString() : "Player");
            server.getPlayerList().add(made);
            if (!HELPER) {
                made.loadData(level.dataFolder());
            }
            return made;
        });
        player.setId(o.has("id") ? o.get("id").getAsInt() : player.getId() == 0 ? level.getNextEntityId() : player.getId()); // Horizon's, which riders and hits name
        if (withClient && (client == null || client.serverPlayer() == null)) {
            try {
                if (client == null) {
                    boolean side = Sides.client(true);
                    client = BridgeClient.create(this);
                    Sides.client(side);
                }
                client.follow(player);
            } catch (ReflectiveOperationException | IOException e) {
                throw new IllegalStateException("could not set up the mods' client side", e);
            }
        }
        if (!HELPER && client != null && client.serverPlayer() == player && announced.add(uuid)) {
            // Once the client side follows them, so what the mods send on joining reaches it.
            boolean side = Sides.client(true);
            BridgeLives.level(net.minecraft.client.Minecraft.getInstance().level, "Load");
            Sides.client(side);
            server.playerJoined(player);
        }
        JsonArray at = o.has("pos") && o.get("pos").isJsonArray() ? o.getAsJsonArray("pos") : null;
        net.minecraft.world.phys.Vec3 position = at == null ? net.minecraft.world.phys.Vec3.ZERO
                : new net.minecraft.world.phys.Vec3(at.get(0).getAsDouble(), at.get(1).getAsDouble(), at.get(2).getAsDouble());
        player.windowed = o.has("windowed") && o.get("windowed").getAsBoolean();
        player.update(level, position, o.has("sneaking") && o.get("sneaking").getAsBoolean(),
                o.has("creative") && o.get("creative").getAsBoolean(), o.has("spectator") && o.get("spectator").getAsBoolean());
        player.body(o);
        if (o.has("inventory") && o.get("inventory").isJsonArray()) {
            player.applyInventory(o.getAsJsonArray("inventory"));
        }
        if (o.has("selected") && o.get("selected").isJsonPrimitive()) {
            int slot = o.get("selected").getAsInt();
            if (slot >= 0 && slot < 9) {
                player.getInventory().setSelectedSlot(slot);
            }
        }
        if (o.has("xp") && o.get("xp").isJsonObject()) {
            JsonObject xp = o.getAsJsonObject("xp");
            player.experience(xp.get("level").getAsInt(), xp.get("progress").getAsFloat(), xp.get("total").getAsInt());
        }
        if (withClient && client.serverPlayer() == player) {
            client.follow(player); // the client side holds what they hold now, before a menu opens from it
        }
        return player;
    }

    /** Something a mod did to a player that Horizon must carry out: {@code {"player","kind",...}}. */
    void toPlayer(BridgePlayer player, String kind, java.util.function.Consumer<JsonObject> fill) {
        JsonObject m = object("player", player.getUUID());
        m.addProperty("kind", kind);
        fill.accept(m);
        toPlayers.add(m);
    }

    /**
     * An item entity the mods' code adds to the world (a block's drops, an item it throws):
     * Horizon spawns it with the stack's full data, its motion and pickup delay.
     */
    void spawnItem(net.minecraft.world.entity.item.ItemEntity entity) {
        if (entity.getItem().isEmpty()) {
            return;
        }
        JsonObject m = object("kind", "item");
        if (item(m, entity)) {
            m.addProperty("born", ++lastBorn);
            born.put(lastBorn, entity);
            toPlayers.add(m);
        }
    }

    /**
     * The items this request dropped, by the number Horizon is told of each under: mods break a block and pick
     * up what fell in one go, so until the request ends they are in the world here too.
     */
    private static final java.util.Map<Integer, net.minecraft.world.entity.item.ItemEntity> born = new java.util.LinkedHashMap<>();
    private int lastBorn;

    static java.util.Collection<net.minecraft.world.entity.item.ItemEntity> born() {
        return born.values();
    }

    /** What Horizon is told at a request's end: the items dropped as they are now, but for those taken again. */
    private JsonArray settled() {
        JsonArray out = new JsonArray();
        for (JsonElement e : toPlayers.deepCopy()) {
            JsonObject m = e.getAsJsonObject();
            var item = m.has("born") ? born.remove(m.remove("born").getAsInt()) : null;
            if (item == null || !item.isRemoved() && !item.getItem().isEmpty() && item(m, item)) {
                out.add(m);
            }
        }
        return out;
    }

    private boolean item(JsonObject m, net.minecraft.world.entity.item.ItemEntity entity) {
        var stack = entity.getItem();
        var encoded = ItemStack.CODEC.encodeStart(
                HorizonExport.registries().createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE), stack);
        if (encoded.isError()) {
            note("dropped " + stack + " left out: " + encoded.error().get().message());
            return false;
        }
        int delay = 10;
        try {
            java.lang.reflect.Field f = net.minecraft.world.entity.item.ItemEntity.class.getDeclaredField("pickupDelay");
            f.setAccessible(true);
            delay = f.getInt(entity);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // vanilla's default for a block's drop
        }
        var motion = entity.getDeltaMovement();
        JsonArray at = new JsonArray();
        at.add(entity.getX());
        at.add(entity.getY());
        at.add(entity.getZ());
        m.add("at", at);
        m.addProperty("nbt", "{Item:" + encoded.getOrThrow() + ",PickupDelay:" + delay + "s,Motion:["
                + motion.x + "d," + motion.y + "d," + motion.z + "d]}");
        return true;
    }

    /**
     * An entity the mods' code adds (a mob, a projectile, a boat): Horizon spawns it with its full
     * saved data. A mod's own entity type Horizon cannot have is spawned as the vanilla type of the
     * same class (a mod's boat as a boat), or left out (noted) when it has its own class.
     */
    void spawnEntity(net.minecraft.world.entity.Entity entity) {
        if (entity instanceof net.minecraft.world.entity.item.ItemEntity item) {
            spawnItem(item);
            return;
        }
        var key = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
        String kind = key.toString();
        boolean twin = BridgeCreatures.adopt(entity, level);
        if (!twin && !"minecraft".equals(key.getNamespace())) {
            var vanilla = BridgeEntities.vanillaOf(entity, level);
            if (vanilla == null) {
                note("the mods added " + key + ", left out: its own kind of entity is not bridged yet");
                return;
            }
            kind = BuiltInRegistries.ENTITY_TYPE.getKey(vanilla).toString();
            note("the mods added " + key + ", spawned as " + kind + " (Horizon has no such entity type)");
        }
        var out = net.minecraft.world.level.storage.TagValueOutput.createWithContext(
                net.minecraft.util.ProblemReporter.DISCARDING, HorizonExport.registries());
        entity.saveWithoutId(out);
        var tag = out.buildResult();
        if (twin) {
            tag.put("horizon:attachments", BridgeCreatures.kept(entity, level));
        } else {
            tag.remove("UUID");
        }
        tag.remove("Pos");
        JsonObject m = object("kind", "entity");
        m.addProperty("type", kind);
        String dim = askingIn != null ? askingIn : BridgeDimensions.requestedDimension();
        if (dim != null) {
            m.addProperty("dim", dim);
        }
        JsonArray at = new JsonArray();
        at.add(entity.getX());
        at.add(entity.getY());
        at.add(entity.getZ());
        m.add("at", at);
        m.addProperty("nbt", tag.toString());
        toPlayers.add(m);
    }

    /** A vanilla block's data the mods' code wrote (a beehive's bees): Horizon's copy takes it. */
    void sendBlockData(String dim, BlockPos pos, net.minecraft.world.level.block.Block block, net.minecraft.nbt.CompoundTag data) {
        JsonObject m = object("kind", "block_data");
        m.addProperty("dim", dim);
        m.addProperty("block", BuiltInRegistries.BLOCK.getKey(block).toString());
        JsonArray at = new JsonArray();
        at.add(pos.getX());
        at.add(pos.getY());
        at.add(pos.getZ());
        m.add("at", at);
        m.addProperty("nbt", data.toString());
        toPlayers.add(m);
    }

    /** A message a mod sends a player: Horizon shows it. */
    void tell(BridgePlayer player, String kind, net.minecraft.network.chat.Component message) {
        JsonObject m = object("player", player.getUUID());
        m.addProperty("kind", kind);
        m.add("text", BridgeText.of(message));
        toPlayers.add(m);
    }

    /** A sound a mod plays at a position: Horizon plays it to the players near it. */
    void sound(net.minecraft.sounds.SoundEvent sound, net.minecraft.sounds.SoundSource source, double x, double y, double z,
            float volume, float pitch) {
        JsonObject m = new JsonObject();
        m.addProperty("kind", "sound");
        m.addProperty("sound", sound.location().toString());
        m.addProperty("source", source.getName());
        JsonArray at = new JsonArray();
        at.add(x);
        at.add(y);
        at.add(z);
        m.add("at", at);
        m.addProperty("volume", volume);
        m.addProperty("pitch", pitch);
        inDimension(m);
        toPlayers.add(m);
    }

    /** A message about the world names the mod dimension it happens in, if it is in one. */
    private void inDimension(JsonObject m) {
        String dim = askingIn != null ? askingIn : BridgeDimensions.requestedDimension();
        if (dim != null) {
            m.addProperty("dim", dim);
        }
    }

    /** A level event (a block's break particles and sound, a door's creak): Horizon plays it. */
    void levelEvent(int type, net.minecraft.core.BlockPos pos, int data) {
        JsonObject m = object("kind", "level_event");
        m.addProperty("id", type);
        JsonArray at = new JsonArray();
        at.add(pos.getX());
        at.add(pos.getY());
        at.add(pos.getZ());
        m.add("at", at);
        m.addProperty("data", data);
        inDimension(m);
        toPlayers.add(m);
    }

    /**
     * Particles: their type and options as {@code /particle} writes them ({@code minecraft:dust}
     * then its options, {@code {color:[1.0,0.0,0.0],scale:1.0}}).
     */
    void particles(net.minecraft.core.particles.ParticleOptions particle, boolean force, double x, double y, double z,
            int count, double dx, double dy, double dz, double speed) {
        String name = BuiltInRegistries.PARTICLE_TYPE.getKey(particle.getType()).toString();
        try {
            var encoded = net.minecraft.core.particles.ParticleTypes.CODEC.encodeStart(
                    level.registryAccess().createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE), particle).result();
            if (encoded.isPresent() && encoded.get() instanceof net.minecraft.nbt.CompoundTag tag) {
                tag.remove("type");
                if (!tag.isEmpty()) {
                    name += tag.toString();
                }
            }
        } catch (RuntimeException e) {
            // Its type alone.
        }
        JsonObject m = object("kind", "particle");
        m.addProperty("particle", name);
        JsonArray at = new JsonArray();
        at.add(x);
        at.add(y);
        at.add(z);
        m.add("at", at);
        JsonArray spread = new JsonArray();
        spread.add(dx);
        spread.add(dy);
        spread.add(dz);
        m.add("spread", spread);
        m.addProperty("speed", speed);
        m.addProperty("count", count);
        m.addProperty("force", force);
        inDimension(m);
        toPlayers.add(m);
    }

    /** An entity event (a mob's attack swing, its hurt flash, its death smoke) on the entity's body. */
    void entityEvent(net.minecraft.world.entity.Entity entity, byte event) {
        JsonObject m = object("kind", "entity_event");
        m.addProperty("uuid", entity.getUUID().toString());
        m.addProperty("id", event & 0xFF);
        toPlayers.add(m);
    }

    BlockState blockState(BlockPos pos) {
        JsonObject q = object("q", "get");
        q.add("pos", pos(pos));
        JsonObject answer = ask(q);
        JsonElement state = answer.get("state");
        return state == null || state.isJsonNull() ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()
                : parse(state.getAsString());
    }

    /**
     * A section of Horizon's world, copied ({@code q:"section"}: a palette of state names and 4096
     * indices into it, x fastest, then z, then y).
     */
    net.minecraft.world.level.chunk.LevelChunkSection section(int sx, int sy, int sz) {
        JsonObject q = object("q", "section");
        JsonArray at = new JsonArray();
        at.add(sx);
        at.add(sy);
        at.add(sz);
        q.add("at", at);
        List<Integer> place = List.of(sx, sy, sz);
        Copied before = featureWrites == null ? null : COPIED.get(place);
        if (before != null) {
            q.addProperty("have", before.hash);
        }
        JsonObject answer = ask(q);
        var section = new net.minecraft.world.level.chunk.LevelChunkSection(
                sectionFactory());
        JsonArray palette = answer.getAsJsonArray("palette");
        boolean same = before != null && answer.has("same");
        String data = same ? before.data : palette == null ? "" : answer.get("data").getAsString();
        if (!same && (palette == null || data.length() != 4096 && palette.size() != 1)) {
            MISSING_SECTIONS.add(section);
            return section;
        }
        BlockState[] states = same ? before.states : new BlockState[palette.size()];
        for (int i = 0; i < states.length && !same; i++) {
            states[i] = palette.get(i).isJsonNull() ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()
                    : parse(palette.get(i).getAsString());
        }
        if (answer.has("hash")) {
            COPIED.put(place, new Copied(answer.get("hash").getAsString(), states, data));
        }
        for (int i = 0; i < 4096 && !(data.isEmpty() && states[0].isAir()); i++) {
            BlockState state = states[data.isEmpty() ? 0 : data.charAt(i) - 0x100];
            if (!state.isAir()) {
                section.setBlockState(i & 15, i >> 8, (i >> 4) & 15, state, false);
            }
        }
        return section;
    }

    /** What a section held when world generation last read it; Horizon says whether it still does. */
    private record Copied(String hash, BlockState[] states, String data) {
    }

    private static final java.util.Map<List<Integer>, Copied> COPIED = new java.util.LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<List<Integer>, Copied> eldest) {
            return size() > 1024;
        }
    };

    private static net.minecraft.core.RegistryAccess sectionRegistries;
    private static net.minecraft.world.level.chunk.PalettedContainerFactory sectionFactory;

    /** Makes empty sections: built once for the registries, as building one costs more than a section. */
    private static synchronized net.minecraft.world.level.chunk.PalettedContainerFactory sectionFactory() {
        var registries = HorizonExport.registries();
        if (sectionFactory == null || sectionRegistries != registries) {
            sectionRegistries = registries;
            sectionFactory = net.minecraft.world.level.chunk.PalettedContainerFactory.create(registries);
        }
        return sectionFactory;
    }

    /** Sections Horizon could not give (their chunk is not loaded): read as air, but not known to be air. */
    private static final java.util.Set<net.minecraft.world.level.chunk.LevelChunkSection> MISSING_SECTIONS =
            java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

    static boolean missing(net.minecraft.world.level.chunk.LevelChunkSection section) {
        return MISSING_SECTIONS.contains(section);
    }

    /** Asks Horizon to update the block or fluid {@code id} at {@code pos} in {@code delay} ticks. */
    void scheduleTick(BlockPos pos, String kind, String id, int delay) {
        JsonObject q = object("q", "tick");
        q.add("pos", pos(pos));
        q.addProperty("kind", kind);
        q.addProperty("id", id);
        q.addProperty("delay", delay);
        ask(q);
    }

    boolean setBlock(BlockPos pos, BlockState state, int flags) {
        if (featureWrites != null) {
            // A feature's writes go back with its answer, all at once, in its order.
            JsonArray w = pos(pos);
            w.add(BlockStateParser.serialize(state));
            featureWrites.add(w);
            return true;
        }
        JsonObject q = object("q", "set");
        q.add("pos", pos(pos));
        q.addProperty("state", BlockStateParser.serialize(state));
        q.addProperty("flags", flags);
        if (!quiet) {
            notes.add("set " + pos.toShortString() + " " + BlockStateParser.serialize(state));
        }
        JsonElement ok = ask(q).get("ok");
        return ok != null && ok.getAsBoolean();
    }

    /** What Horizon's block entity at {@code pos} holds, or null where there is none to read. */
    net.minecraft.nbt.CompoundTag blockEntityData(BlockPos pos) {
        if (featureWrites != null) {
            return null; // The feature places the block itself: it is not in the world yet.
        }
        JsonObject q = object("q", "block_entity");
        q.add("pos", pos(pos));
        JsonObject a = ask(q);
        return a.has("nbt") && a.get("nbt").isJsonObject() ? (net.minecraft.nbt.CompoundTag) BridgeNeighbours.tag(a.get("nbt")) : null;
    }

    /** The structures at {@code pos}, by id: those with a piece there, or whose whole box holds it. */
    List<String> structuresAt(BlockPos pos, boolean piece) {
        List<String> out = new ArrayList<>();
        if (featureWrites != null) {
            return out; // Horizon is making this chunk: it holds no answer yet.
        }
        if (System.nanoTime() - structuresAsked > 1_000_000_000L) {
            structures.clear(); // asked for a player's place every tick; one may have been made since
            structuresAsked = System.nanoTime();
        }
        Object at = List.of(askingIn == null ? level.dimension().identifier().toString() : askingIn, pos.immutable(), piece);
        if (structures.get(at) instanceof List<String> known) {
            return known;
        }
        JsonObject q = object("q", "structures");
        q.add("pos", pos(pos));
        q.addProperty("piece", piece);
        JsonObject a = ask(q);
        if (a.has("ids")) {
            a.getAsJsonArray("ids").forEach(id -> out.add(id.getAsString()));
        }
        structures.put(at, out);
        return out;
    }

    private final java.util.Map<Object, List<String>> structures = new java.util.HashMap<>();
    private long structuresAsked;

    void removeBlockEntity(BlockPos pos) {
        if (featureWrites == null) {
            JsonObject q = object("q", "remove_block_entity");
            q.add("pos", pos(pos));
            ask(q);
        }
    }

    MinecraftServer server() {
        return server == null ? BridgeServer.current() : server; // while it is made, too
    }

    /** The block and sky light at {@code pos} in the world Horizon answers for, or null where it can't say. */
    int[] light(BlockPos pos) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        String box = lights.box(askingIn == null ? level.dimension().identifier().toString() : askingIn, x >> 3, y >> 3, z >> 3, () -> {
            JsonObject q = object("q", "light");
            q.add("box", pos(new BlockPos(x & ~7, y & ~7, z & ~7)));
            JsonObject a = ask(q);
            return a.has("light") ? a.get("light").getAsString() : "";
        });
        if (box.isEmpty()) {
            return null;
        }
        int light = box.charAt((y & 7) << 6 | (z & 7) << 3 | x & 7) - 0x100;
        return new int[] {light >> 4, light & 15};
    }

    final LightBoxes lights = new LightBoxes();

    private long lastBlockEntitySave;

    /** While a feature places: its block writes, sent with its answer ([x, y, z, state] each). */
    private JsonArray featureWrites;

    private static <T> void setRule(net.minecraft.world.level.gamerules.GameRules rules,
            net.minecraft.world.level.gamerules.GameRule<T> rule, String value) {
        rule.deserialize(value).ifSuccess(v -> rules.set(rule, v, null));
    }

    /** True while world generation places a feature: its many writes are not noted. */
    private boolean quiet;

    /**
     * The height of heightmap {@code type} at (x, z) in the world Horizon answers for, or
     * {@code fallback} where it can't say. {@code keep} is handed the whole chunk's, if they came;
     * {@code none} runs where Horizon has none.
     */
    int height(net.minecraft.world.level.levelgen.Heightmap.Types type, int x, int z, int fallback,
            java.util.function.Consumer<int[]> keep, Runnable none) {
        JsonObject q = object("q", "height");
        q.addProperty("kind", type.name());
        q.addProperty("x", x);
        q.addProperty("z", z);
        JsonObject answer = ask(q);
        if (answer.has("all")) {
            JsonArray all = answer.getAsJsonArray("all");
            int[] heights = new int[all.size()];
            for (int i = 0; i < heights.length; i++) {
                heights[i] = all.get(i).getAsInt();
            }
            keep.accept(heights);
            return heights[(x & 15) + (z & 15) * 16];
        }
        JsonElement y = answer.get("y");
        if (y == null || y.isJsonNull()) {
            none.run();
            return fallback;
        }
        return y.getAsInt();
    }

    void note(String what) {
        notes.add(what);
    }

    /** An exception the mods' code threw that the call went on past: its trace goes back with the answer. */
    void problem(String what) {
        problems.add(what);
    }

    void problem(Throwable e) {
        problems.add(trace(e));
    }

    BridgeClient client() {
        return client;
    }

    private static String trace(Throwable e) {
        StringWriter trace = new StringWriter();
        e.printStackTrace(new PrintWriter(trace));
        return trace.toString();
    }

    /** Questions asked so far (a feature's count goes in its answer). */
    private int asks;

    /**
     * The mods' code read a chunk of another dimension that was not loaded: on Java the read would
     * load it; here Horizon loads it after the call, and the code runs again then (only where {@link #runsAgain}).
     */
    boolean runsAgain;

    static final class ChunkNotLoaded extends RuntimeException {
        ChunkNotLoaded() {
            super("a chunk of another dimension is loading", null, false, false);
        }
    }

    /** The dimension the questions asked now are about, when not the request's (a portal's far side). */
    private String askingIn;

    /** Runs {@code ask} with its questions about {@code dimension} (null: the request's own). */
    <T> T askingIn(String dimension, java.util.function.Supplier<T> ask) {
        String outer = askingIn;
        askingIn = dimension;
        try {
            return ask.get();
        } finally {
            askingIn = outer;
        }
    }

    /** The thread that talks to Horizon. */
    private Thread serving;

    /** {@link Storages}: another engine's storage asked, through Horizon. */
    JsonObject storage(net.minecraft.world.level.Level level, BlockPos pos, net.minecraft.core.Direction side, JsonArray moves, String fits) {
        JsonObject question = object("q", "storage");
        question.add("pos", pos(pos));
        if (side != null) {
            question.addProperty("side", side.getSerializedName());
        }
        if (moves != null) {
            question.add("moves", moves);
        }
        if (fits != null) {
            question.addProperty("fits", fits);
        }
        return askingIn(((BridgeLevel) level).elsewhere(), () -> ask(question));
    }

    private JsonObject ask(JsonObject question) {
        if (serving != null && serving != Thread.currentThread()) {
            // A mod's own thread: the answer would reach the serving thread instead. As with no world at hand.
            JsonObject nothing = object("ok", false);
            nothing.add("state", com.google.gson.JsonNull.INSTANCE);
            return nothing;
        }
        if (askingIn != null && question.has("q")) {
            question.addProperty("dim", askingIn);
        }
        asks++;
        send(question);
        try {
            while (true) {
                String line = in.readLine();
                if (line == null) {
                    throw new IllegalStateException("Horizon closed the bridge");
                }
                JsonObject message = JsonParser.parseString(line).getAsJsonObject();
                if (!message.has("op")) {
                    if (message.has("missing")) {
                        // Another dimension's chunk, not loaded: Horizon loads it after this call.
                        if (runsAgain) {
                            throw new ChunkNotLoaded();
                        }
                        // A tick or an event that fell over here would leave its mod half made: an empty place instead.
                        JsonObject nothing = object("ok", false);
                        nothing.add("state", com.google.gson.JsonNull.INSTANCE);
                        return nothing;
                    }
                    return message;
                }
                // Horizon's answer set off a hook of a bridged block (a neighbour's shape update
                // after a write): a request inside this one. It is served at once; what this
                // request has gathered so far is kept apart from it.
                List<String> outerNotes = new ArrayList<>(notes);
                List<String> outerProblems = new ArrayList<>(problems);
                JsonArray outerPlayers = toPlayers.deepCopy();
                boolean outerQuiet = quiet;
                String outerIn = askingIn;
                askingIn = null;
                Runnable outerDimension = BridgeDimensions.aside();
                String op = message.get("op").getAsString();
                // A chunk made while this request waits for it: the request may have noted its neighbours as not there.
                Runnable outerCopies = level != null && (op.equals("feature") || op.equals("piece")) ? level.bridgeChunks().aside() : () -> { };
                try {
                    handle(message);
                } finally {
                    outerCopies.run();
                    outerDimension.run();
                    askingIn = outerIn;
                }
                notes.clear();
                notes.addAll(outerNotes);
                problems.clear();
                problems.addAll(outerProblems);
                while (!toPlayers.isEmpty()) {
                    toPlayers.remove(0);
                }
                toPlayers.addAll(outerPlayers);
                quiet = outerQuiet;
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private void send(JsonObject message) {
        out.print(MARK + GSON.toJson(message) + "\n");
        out.flush();
    }

    private static BlockState parse(String state) {
        try {
            return BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, state, false).blockState();
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            String block = state.split("\\[", 2)[0];
            var id = net.minecraft.resources.Identifier.tryParse(block);
            if (id != null && !BuiltInRegistries.BLOCK.containsKey(id)) {
                // Another loader's mods' block (Fabric's and NeoForge's mods run in two processes):
                // a stand-in this process's mods' code can read, solid and never replaced, so
                // their world generation does not build into it or over it.
                if (FOREIGN.add(block)) {
                    System.err.println("Copperbrew: " + block + " belongs to the other loader's mods; read here as bedrock");
                }
                return net.minecraft.world.level.block.Blocks.BEDROCK.defaultBlockState();
            }
            throw new IllegalArgumentException("not a block state Minecraft knows: " + state, e);
        }
    }

    /** The other loader's blocks met so far (each named once in the log). */
    private static final java.util.Set<String> FOREIGN = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** What a mod item's own model draws for a stack (Horizon draws those sprites): {@link BridgeItemModels#layers}. */
    private void itemLayers(JsonObject request, JsonObject done) {
        ItemStack stack = ItemStack.EMPTY;
        try {
            var ops = HorizonExport.registries().createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE);
            stack = ItemStack.CODEC.parse(ops, net.minecraft.nbt.TagParser.parseCompoundFully(request.get("stack").getAsString()))
                    .result().orElse(ItemStack.EMPTY);
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException | RuntimeException e) {
            done.addProperty("error", "stack not read: " + e);
        }
        if (!stack.isEmpty()) {
            done.add("layers", BridgeItemModels.layers(stack));
        }
    }

    private static ItemStack stack(JsonObject request) {
        JsonElement item = request.get("item");
        if (item == null) {
            return ItemStack.EMPTY;
        }
        int count = request.has("count") ? request.get("count").getAsInt() : 1;
        return new ItemStack(BuiltInRegistries.ITEM.getValue(Identifier.parse(item.getAsString())), count);
    }

    static BlockPos pos(JsonArray a) {
        return new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt());
    }

    private static JsonArray pos(BlockPos p) {
        JsonArray a = new JsonArray();
        a.add(p.getX());
        a.add(p.getY());
        a.add(p.getZ());
        return a;
    }

    private static JsonObject object(String key, Object value) {
        JsonObject o = new JsonObject();
        if (value instanceof Boolean b) {
            o.addProperty(key, b);
        } else {
            o.addProperty(key, String.valueOf(value));
        }
        return o;
    }

    static Block block(String id) {
        return BuiltInRegistries.BLOCK.getValue(Identifier.parse(id));
    }
}
