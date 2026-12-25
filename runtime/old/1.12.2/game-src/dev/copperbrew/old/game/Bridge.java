package dev.copperbrew.old.game;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.copperbrew.old.Start;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import net.minecraft.block.Block;
import net.minecraft.block.IGrowable;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.EnumActionResult;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.common.ForgeHooks;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.eventhandler.Event;

/**
 * The Java end of the bridge to Horizon, as {@code dev.copperbrew.fabric.game.Bridge} describes it: a JSON
 * object a line; requests come in, and questions about the world go out while one is served.
 */
final class Bridge {
    /** A process beside the main one that only makes chunks: what it makes of the mods' block entities, that one keeps. */
    static final boolean HELPER = Boolean.getBoolean("copperbrew.bridge.helper");

    private Bridge() {
    }

    private static final String MARK = "\u0001cb ";
    private static final Gson GSON = new Gson();
    private static BufferedReader in;
    private static final List<String> NOTES = new ArrayList<>();
    private static final List<String> PROBLEMS = new ArrayList<>();
    private static JsonArray toPlayers = new JsonArray();
    private static final Random RANDOM = new Random();
    /** The dimension the request is about: a question about another names it. */
    static String here = "minecraft:overworld";
    private static long saved;

    /** Serves Horizon until it closes the bridge. */
    static void serve() throws IOException {
        in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        JsonObject ready = new JsonObject();
        ready.addProperty("ready", true);
        send(ready);
        String line;
        while ((line = in.readLine()) != null) {
            if (!line.trim().isEmpty()) {
                handle(new JsonParser().parse(line).getAsJsonObject());
            }
        }
    }

    private static void handle(JsonObject request) {
        NOTES.clear();
        PROBLEMS.clear();
        toPlayers = new JsonArray();
        String outer = here;
        boolean ticking = BridgeWorld.kept;
        BridgeWorld.kept = false;
        JsonObject done = new JsonObject();
        done.addProperty("done", true);
        String op = request.get("op").getAsString();
        boolean window = op.equals("render") || op.equals("input");
        if (!window) {
            BridgeWorld.epoch++;
        }
        try {
            if (request.has("dim") && !request.get("dim").isJsonNull()) {
                here = request.get("dim").getAsString();
            } else if (!window) {
                here = "minecraft:overworld";
            }
            run(op, request, done);
            if (!window && BridgeServer.current != null) {
                BridgeServer.settle();
            }
        } catch (Throwable e) {
            done.addProperty("error", e.toString());
            done.addProperty("trace", trace(e));
        }
        Client.answer(done);
        try {
            if (HELPER) {
                JsonArray made = new JsonArray();
                for (WorldServer each : net.minecraftforge.common.DimensionManager.getWorlds()) {
                    NBTTagCompound one = new NBTTagCompound();
                    one.setTag("tiles", ((BridgeWorld) each).taken());
                    one.setString("dim", ((BridgeWorld) each).name);
                    if (!one.getTagList("tiles", 10).isEmpty()) {
                        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                        CompressedStreamTools.writeCompressed(one, out);
                        made.add(java.util.Base64.getEncoder().encodeToString(out.toByteArray()));
                    }
                }
                if (made.size() > 0) {
                    done.add("adopt", made);
                }
            } else if (!window && BridgeServer.current != null && (op.equals("save") || System.nanoTime() - saved > 5_000_000_000L)) {
                BridgeServer.current.save();
                saved = System.nanoTime();
            }
        } catch (RuntimeException | IOException e) {
            done.addProperty("save_error", e.toString());
        }
        JsonObject inventories = new JsonObject();
        for (BridgePlayer player : BridgeServer.players()) {
            player.reportVitals();
            JsonArray changes = player.inventoryChanges();
            if (changes.size() > 0) {
                inventories.add(player.getUniqueID().toString(), changes);
            }
        }
        if (inventories.size() > 0) {
            done.add("inventories", inventories);
        }
        if (!PROBLEMS.isEmpty()) {
            done.add("problems", GSON.toJsonTree(PROBLEMS));
        }
        done.add("notes", GSON.toJsonTree(NOTES));
        done.add("players", toPlayers);
        here = outer;
        BridgeWorld.kept = ticking;
        BridgeWorld.epoch++;
        send(done);
    }

    /** Ops answered when no world is open. */
    private static final Set<String> ANY_TIME = new HashSet<>(java.util.Arrays.asList("ping", "save", "adopt", "rules", "tick", "render", "input", "server_end"));

    private static void run(String op, JsonObject request, JsonObject done) throws Exception {
        if (op.equals("world")) {
            BridgeServer.open(new File(request.get("dir").getAsString(), HELPER ? "1.12.2-helper" : "1.12.2"));
            return;
        }
        if (BridgeServer.current == null) {
            if (ANY_TIME.contains(op)) {
                return;
            }
            BridgeServer.open(new File(System.getProperty("copperbrew.bridge.data", "bridge")));
        }
        BridgeWorld world = BridgeServer.world(here);
        BlockPos pos = request.has("pos") && request.get("pos").isJsonArray() && !op.equals("portal") ? pos(request.getAsJsonArray("pos")) : null;
        IBlockState state = request.has("state") && request.get("state").isJsonPrimitive() ? Names.state(request.get("state").getAsString()) : null;
        switch (op) {
            case "placed" -> {
                world.getTileEntity(pos);
                BridgePlayer player = player(request);
                Names.Kind kind = Names.kind(request.get("item").getAsString());
                ItemStack stack = kind == null ? ItemStack.EMPTY : new ItemStack(kind.item(), request.has("count") ? request.get("count").getAsInt() : 1, kind.damage());
                if (player != null) {
                    state.getBlock().onBlockPlacedBy(world, pos, state, player, stack);
                }
                world.refresh(pos);
                done.addProperty("state", Names.of(world.getBlockState(pos)));
            }
            case "use", "use_item" -> {
                BridgePlayer player = player(request);
                EnumHand hand = hand(request);
                boolean skip = player.isSneaking() && !(player.getHeldItemMainhand().getItem().doesSneakBypassUse(player.getHeldItemMainhand(), world, pos, player)
                        && player.getHeldItemOffhand().getItem().doesSneakBypassUse(player.getHeldItemOffhand(), world, pos, player))
                        && !(player.getHeldItemMainhand().isEmpty() && player.getHeldItemOffhand().isEmpty());
                Vec3d hit = hit(request, pos);
                boolean used = !skip && state.getBlock().onBlockActivated(world, pos, state, player, hand, face(request),
                        (float) (hit.x - pos.getX()), (float) (hit.y - pos.getY()), (float) (hit.z - pos.getZ()));
                done.addProperty("result", used ? "success" : "pass");
            }
            case "click" -> click(request, done, world, pos);
            case "item" -> {
                BridgePlayer player = player(request);
                Neighbours.load(world, request.getAsJsonArray("entities"));
                try {
                    Items.act(request, done, player, world, hand(request), pos == null ? player.getPosition() : pos, face(request), hit(request, pos == null ? player.getPosition() : pos));
                    done.add("entities", Neighbours.changes());
                } finally {
                    Neighbours.clear();
                }
            }
            case "bonemeal_target" -> done.addProperty("valid", state.getBlock() instanceof IGrowable plant && plant.canGrow(world, pos, state, false));
            case "bonemeal_success" -> done.addProperty("success", state.getBlock() instanceof IGrowable plant && plant.canUseBonemeal(world, RANDOM, pos, state));
            case "bonemeal" -> {
                if (state.getBlock() instanceof IGrowable plant) {
                    plant.grow(world, RANDOM, pos, state);
                }
            }
            case "creatures" -> creatures(request, done, world);
            case "server_end" -> {
                FMLCommonHandler.instance().onPostServerTick();
                BridgeServer.current.tickCounter++;
            }
            case "will_destroy" -> {
                BridgePlayer player = player(request);
                if (player != null) {
                    world.broken(pos, state, player);
                }
            }
            case "block_tick" -> state.getBlock().updateTick(world, pos, state, RANDOM);
            case "random_tick" -> state.getBlock().randomTick(world, pos, state, RANDOM);
            case "shape" -> {
                world.pretend(pos(request.getAsJsonArray("neighbour_pos")), Names.state(request.get("neighbour").getAsString()));
                done.addProperty("state", Names.of(world.actual(pos, state)));
            }
            case "neighbor" -> {
                state.neighborChanged(world, pos, Names.block(request.get("changed").getAsString()), pos);
                for (EnumFacing side : EnumFacing.values()) {
                    state.getBlock().onNeighborChange(world, pos, pos.offset(side));
                }
                world.refresh(pos);
            }
            case "rules" -> request.getAsJsonObject("rules").entrySet().forEach(e -> {
                String rule = OLD_RULES.get(e.getKey());
                if (rule != null) {
                    BridgeServer.world(0).getGameRules().setOrCreateGameRule(rule, e.getValue().getAsString());
                }
            });
            case "ping" -> done.addProperty("pong", true);
            case "save", "tick" -> {
            }
            case "adopt" -> {
                for (JsonElement e : request.getAsJsonArray("block_entities")) {
                    NBTTagCompound one = CompressedStreamTools.readCompressed(new java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(e.getAsString())));
                    BridgeServer.world(one.getString("dim")).adopt(one.getTagList("tiles", 10));
                }
            }
            case "feature" -> Generation.feature(request, done);
            case "craft" -> Recipes.craft(world, request, done);
            case "render" -> {
                JsonArray size = request.getAsJsonArray("size");
                JsonArray mouse = request.getAsJsonArray("mouse");
                done.add("draw", Client.render(size.get(0).getAsInt(), size.get(1).getAsInt(), mouse.get(0).getAsInt(), mouse.get(1).getAsInt(),
                        request.has("delta") ? request.get("delta").getAsFloat() : 0));
            }
            case "input" -> done.addProperty("used", Client.input(request));
            case "predict_use" -> {
            }
            case "biomes", "chunk", "structure", "piece", "portal", "item_layers" -> {
                // shortcut: this game makes none of these yet; see docs/known-bugs.md
            }
            default -> throw new IllegalArgumentException("unknown op " + op);
        }
    }

    private static final java.util.Map<String, String> OLD_RULES = java.util.Map.of("minecraft:mob_griefing", "mobGriefing", "minecraft:keep_inventory", "keepInventory",
            "minecraft:spawn_mobs", "doMobSpawning", "minecraft:mob_drops", "doMobLoot", "minecraft:block_drops", "doTileDrops", "minecraft:advance_time", "doDaylightCycle",
            "minecraft:entity_drops", "doEntityDrops", "minecraft:natural_health_regeneration", "naturalRegeneration", "minecraft:advance_weather", "doWeatherCycle");

    private static void click(JsonObject request, JsonObject done, BridgeWorld world, BlockPos pos) {
        BridgePlayer player = player(request);
        EnumHand hand = hand(request);
        String kind = request.get("kind").getAsString();
        if (request.has("entity")) {
            JsonArray one = new JsonArray();
            one.add(request.get("entity"));
            Neighbours.load(world, one);
            try {
                int id = request.getAsJsonObject("entity").get("id").getAsInt();
                Entity entity = Creatures.twin(id);
                if (entity == null) {
                    entity = Neighbours.first();
                }
                if (entity == null) {
                    return;
                }
                ItemStack held = player.getHeldItem(hand);
                EnumActionResult result = EnumActionResult.PASS;
                switch (kind) {
                    case "item_hurt" -> {
                        if (entity instanceof EntityLivingBase living) {
                            held.getItem().hitEntity(held, living, player);
                        }
                    }
                    case "item_entity" -> {
                        if (entity instanceof EntityLivingBase living && held.interactWithEntity(player, living, hand)) {
                            result = EnumActionResult.SUCCESS;
                        }
                    }
                    case "attack_entity" -> {
                        if (!ForgeHooks.onPlayerAttackTarget(player, entity)) {
                            result = EnumActionResult.FAIL;
                        }
                    }
                    default -> {
                        EnumActionResult event = ForgeHooks.onInteractEntityAt(player, entity, Vec3d.ZERO, hand);
                        event = event != null ? event : ForgeHooks.onInteractEntity(player, entity, hand);
                        if (event != null) {
                            result = event;
                        } else if (Creatures.twin(id) == entity) {
                            if (entity.processInitialInteract(player, hand) || entity instanceof EntityLivingBase living && held.interactWithEntity(player, living, hand)) {
                                result = EnumActionResult.SUCCESS;
                            }
                        }
                    }
                }
                done.addProperty("result", name(result));
                done.add("entities", Neighbours.changes());
            } finally {
                Neighbours.clear();
            }
            return;
        }
        String result = "pass";
        switch (kind) {
            case "use_item" -> {
                EnumActionResult event = ForgeHooks.onItemRightClick(player, hand);
                result = event == null ? "pass" : name(event);
            }
            case "attack_block" -> {
                var event = ForgeHooks.onLeftClickBlock(player, pos, face(request), hit(request, pos));
                if (event.isCanceled()) {
                    result = "fail";
                } else {
                    world.getBlockState(pos).getBlock().onBlockClicked(world, pos, player);
                }
            }
            case "break_block" -> {
                boolean kept = ForgeHooks.onBlockBreakEvent(world, player.interactionManager.getGameType(), player, pos) == -1;
                ItemStack held = player.getHeldItemMainhand();
                result = kept || !held.isEmpty() && held.getItem().onBlockStartBreak(held, pos, player) ? "fail" : "pass";
            }
            default -> {
                var event = ForgeHooks.onRightClickBlock(player, hand, pos, face(request), hit(request, pos));
                result = event.isCanceled() ? name(event.getCancellationResult()) : event.getUseBlock() == Event.Result.DENY ? "fail" : "pass";
            }
        }
        done.addProperty("result", result);
    }

    static String name(EnumActionResult result) {
        return result == EnumActionResult.SUCCESS ? "success" : result == EnumActionResult.FAIL ? "fail" : "pass";
    }

    /** A server tick of one dimension: its creatures, block entities and players, and the client's tick after it. */
    private static void creatures(JsonObject request, JsonObject done, BridgeWorld world) {
        long started = System.nanoTime();
        List<BridgePlayer> players = new ArrayList<>();
        for (JsonElement p : list(request, "players")) {
            if (p.isJsonObject() && p.getAsJsonObject().get("pos") instanceof JsonArray) {
                JsonObject one = new JsonObject();
                one.add("player", p);
                players.add(player(one));
            }
        }
        if (request.has("difficulty")) {
            BridgeServer.current.setDifficultyForAllWorlds(net.minecraft.world.EnumDifficulty.byId(request.get("difficulty").getAsInt()));
        }
        world.keep(list(request, "changed"), list(request, "unloaded"));
        Neighbours.load(world, request.getAsJsonArray("entities"));
        try {
            world.moved(request);
            if (request.has("server_start") && request.get("server_start").getAsBoolean()) {
                FMLCommonHandler.instance().onPreServerTick();
            }
            FMLCommonHandler.instance().onPreWorldTick(world);
            Creatures.tick(world, request, done);
            List<BlockPos> made = new ArrayList<>();
            list(request, "made_block_entities").forEach(p -> made.add(pos(p.getAsJsonArray())));
            world.tickTiles(made, players);
            for (BridgePlayer player : players) {
                player.tick();
            }
            world.sendQueuedBlockEvents();
            FMLCommonHandler.instance().onPostWorldTick(world);
            BridgeServer.settle();
            Client.tick(world, request, done, players);
            done.add("entities", Neighbours.changes());
        } finally {
            Neighbours.clear();
            world.release();
            done.addProperty("java_us", (System.nanoTime() - started) / 1000);
        }
    }

    private static JsonArray list(JsonObject request, String name) {
        return request.get(name) instanceof JsonArray list ? list : new JsonArray();
    }

    /** The player a request names, as Horizon says they are now. */
    private static BridgePlayer player(JsonObject request) {
        if (!(request.get("player") instanceof JsonObject told)) {
            return null;
        }
        BridgePlayer player = BridgeServer.player(UUID.fromString(told.get("uuid").getAsString()), told.has("name") ? told.get("name").getAsString() : "Player", BridgeServer.world(here));
        player.told(told);
        return player;
    }

    private static EnumHand hand(JsonObject request) {
        return request.has("hand") && "off".equals(request.get("hand").getAsString()) ? EnumHand.OFF_HAND : EnumHand.MAIN_HAND;
    }

    private static Vec3d hit(JsonObject request, BlockPos pos) {
        return request.get("hit") instanceof JsonArray h ? vector(h) : new Vec3d(pos).add(0.5, 0.5, 0.5);
    }

    private static EnumFacing face(JsonObject request) {
        return request.get("face") instanceof JsonArray f ? EnumFacing.getFacingFromVector(f.get(0).getAsInt(), f.get(1).getAsInt(), f.get(2).getAsInt()) : EnumFacing.UP;
    }

    static Vec3d vector(JsonArray a) {
        return new Vec3d(a.get(0).getAsDouble(), a.get(1).getAsDouble(), a.get(2).getAsDouble());
    }

    static BlockPos pos(JsonArray a) {
        return new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt());
    }

    static JsonArray array(double... values) {
        JsonArray out = new JsonArray();
        for (double v : values) {
            out.add(v == Math.rint(v) && Math.abs(v) < 1e9 ? new JsonPrimitive((int) v) : new JsonPrimitive(v));
        }
        return out;
    }

    static JsonArray array(BlockPos p) {
        return array(p.getX(), p.getY(), p.getZ());
    }

    // --- what the mods' code does to the world, told with the answer ---

    static JsonObject tell(String kind) {
        JsonObject m = new JsonObject();
        m.addProperty("kind", kind);
        toPlayers.add(m);
        return m;
    }

    static JsonObject tell(BridgeWorld world, String kind) {
        JsonObject m = tell(kind);
        m.addProperty("dim", world.name);
        return m;
    }

    static JsonObject tell(BridgePlayer player, String kind) {
        JsonObject m = tell(kind);
        m.addProperty("player", player.getUniqueID().toString());
        return m;
    }

    static void sound(String dimension, net.minecraft.util.SoundEvent sound, net.minecraft.util.SoundCategory category, double x, double y, double z, float volume, float pitch) {
        sound(dimension, sound.getSoundName().toString(), category, x, y, z, volume, pitch);
    }

    static void sound(String dimension, String sound, net.minecraft.util.SoundCategory category, double x, double y, double z, float volume, float pitch) {
        JsonObject m = tell("sound");
        m.addProperty("dim", dimension);
        m.addProperty("sound", sound);
        m.addProperty("source", category.getName());
        m.add("at", array(x, y, z));
        m.addProperty("volume", volume);
        m.addProperty("pitch", pitch);
    }

    static void note(String what) {
        NOTES.add(what);
    }

    static void problem(Throwable e) {
        PROBLEMS.add(trace(e));
    }

    private static final Set<String> SAID = Collections.synchronizedSet(new HashSet<>());

    /** A fault of the mods' code that comes again and again: told once in the log. */
    static void once(String where, Throwable e) {
        if (SAID.add(where + e)) {
            System.err.println("Copperbrew: " + where + " failed (told once): " + trace(e));
        }
    }

    private static String trace(Throwable e) {
        StringWriter trace = new StringWriter();
        e.printStackTrace(new PrintWriter(trace));
        return trace.toString();
    }

    // --- questions ---

    private static JsonObject question(BridgeWorld world, String q) {
        JsonObject o = new JsonObject();
        o.addProperty("q", q);
        if (!world.name.equals(here)) {
            o.addProperty("dim", world.name);
        }
        return o;
    }

    /** Whether there is a Horizon to ask: not while the mods are only read for the export. */
    private static boolean alone() {
        return in == null;
    }

    private static JsonObject ask(JsonObject question) {
        send(question);
        try {
            while (true) {
                String line = in.readLine();
                if (line == null) {
                    throw new IllegalStateException("Horizon closed the bridge");
                }
                JsonObject message = new JsonParser().parse(line).getAsJsonObject();
                if (!message.has("op")) {
                    return message;
                }
                // The answer set off a hook of a mod's block: served at once, apart from what this request has gathered.
                List<String> notes = new ArrayList<>(NOTES);
                List<String> problems = new ArrayList<>(PROBLEMS);
                JsonArray players = toPlayers;
                Sides.onServer(() -> {
                    handle(message);
                    return null;
                });
                NOTES.clear();
                NOTES.addAll(notes);
                PROBLEMS.clear();
                PROBLEMS.addAll(problems);
                toPlayers = players;
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void send(JsonObject message) {
        Start.OUT.print(MARK + GSON.toJson(message) + "\n");
        Start.OUT.flush();
    }

    /** A section of Horizon's world; null where its chunk is not loaded. */
    static ExtendedBlockStorage section(BridgeWorld world, int x, int y, int z) {
        ExtendedBlockStorage section = new ExtendedBlockStorage(y << 4, true);
        if (alone()) {
            return section;
        }
        JsonObject q = question(world, "section");
        q.add("at", array(x, y, z));
        JsonObject answer = ask(q);
        if (!(answer.get("palette") instanceof JsonArray palette) || !(answer.get("data") instanceof JsonArray data) || data.size() != 4096) {
            return null;
        }
        IBlockState[] states = new IBlockState[palette.size()];
        boolean empty = true;
        for (int i = 0; i < states.length; i++) {
            states[i] = palette.get(i).isJsonNull() ? Blocks.AIR.getDefaultState() : Names.stored(Names.state(palette.get(i).getAsString()));
            empty &= states[i].getBlock() == Blocks.AIR;
        }
        for (int i = 0; i < 4096 && !empty; i++) {
            IBlockState state = states[data.get(i).getAsInt()];
            if (state.getBlock() != Blocks.AIR) {
                section.set(i & 15, i >> 8, i >> 4 & 15, state);
            }
        }
        return section;
    }

    /** The block there as Horizon has it, in its own words; null where its chunk is not loaded. */
    static String get(BridgeWorld world, BlockPos pos) {
        if (alone()) {
            return null;
        }
        JsonObject q = question(world, "get");
        q.add("pos", array(pos));
        JsonElement state = ask(q).get("state");
        return state == null || state.isJsonNull() ? null : state.getAsString();
    }

    static boolean set(BridgeWorld world, BlockPos pos, IBlockState state, int flags) {
        if (Generation.writes != null) {
            Generation.write(pos, state);
            return true;
        }
        if (alone()) {
            return true;
        }
        JsonObject q = question(world, "set");
        q.add("pos", array(pos));
        q.addProperty("state", Names.of(state));
        q.addProperty("flags", flags);
        JsonElement ok = ask(q).get("ok");
        return ok != null && ok.getAsBoolean();
    }

    /** The block and sky light there, or full daylight where Horizon cannot say. */
    static int[] light(BridgeWorld world, BlockPos pos) {
        if (!alone()) {
            JsonObject q = question(world, "light");
            q.add("pos", array(pos));
            JsonObject a = ask(q);
            if (a.has("block") && !a.get("block").isJsonNull()) {
                return new int[] {a.get("block").getAsInt(), a.get("sky").getAsInt()};
            }
        }
        return new int[] {0, 15};
    }

    /** The first free height of a chunk's columns, x fastest; null where Horizon cannot say. */
    static int[] heights(BridgeWorld world, int x, int z) {
        if (alone()) {
            return null;
        }
        JsonObject q = question(world, "height");
        q.addProperty("kind", "MOTION_BLOCKING");
        q.addProperty("x", x << 4);
        q.addProperty("z", z << 4);
        if (!(ask(q).get("all") instanceof JsonArray all)) {
            return null;
        }
        int[] out = new int[256];
        for (int i = 0; i < 256; i++) {
            out[i] = Math.max(0, Math.min(255, all.get(i).getAsInt()));
        }
        return out;
    }

    /** What Horizon's block entity holds, as 26.3 writes it; null where there is none. */
    static NBTTagCompound blockEntity(BridgeWorld world, BlockPos pos) {
        if (Generation.writes != null) {
            return null; // the block is not in the world yet
        }
        if (alone()) {
            return null;
        }
        JsonObject q = question(world, "block_entity");
        q.add("pos", array(pos));
        JsonElement nbt = ask(q).get("nbt");
        return nbt != null && nbt.isJsonObject() ? (NBTTagCompound) Neighbours.tag(nbt) : null;
    }

    static void schedule(BridgeWorld world, BlockPos pos, Block block, int delay) {
        if (Generation.writes != null) {
            return;
        }
        if (!alone()) {
            JsonObject q = question(world, "tick");
            q.add("pos", array(pos));
            q.addProperty("kind", "block");
            String id = Names.of(block.getDefaultState());
            q.addProperty("id", id.indexOf('[') < 0 ? id : id.substring(0, id.indexOf('[')));
            q.addProperty("delay", delay);
            ask(q);
        }
    }

    static JsonElement orNull(String text) {
        return text == null ? JsonNull.INSTANCE : new JsonPrimitive(text);
    }
}
