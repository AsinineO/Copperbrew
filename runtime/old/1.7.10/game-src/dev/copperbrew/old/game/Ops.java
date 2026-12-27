package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.Event;
import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import net.minecraft.block.Block;
import net.minecraft.block.IGrowable;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.common.ForgeHooks;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.ForgeEventFactory;
import net.minecraftforge.event.entity.player.AttackEntityEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;

/** What each of Horizon's requests does in this game, and the questions about its world. */
final class Ops {
    private Ops() {
    }

    private static final Random RANDOM = new Random();

    /** Ops answered when no world is open. */
    private static final Set<String> ANY_TIME = new HashSet<>(java.util.Arrays.asList("ping", "save", "adopt", "rules", "tick", "render", "input", "server_end"));

    static void run(String op, JsonObject request, JsonObject done) throws Exception {
        if (op.equals("world")) {
            BridgeServer.open(new File(request.get("dir").getAsString(), Bridge.HELPER ? "1.7.10-helper" : "1.7.10"));
            return;
        }
        if (BridgeServer.current == null) {
            if (ANY_TIME.contains(op)) {
                return;
            }
            BridgeServer.open(new File(System.getProperty("copperbrew.bridge.data", "bridge")));
        }
        BridgeWorld world = BridgeServer.world(Bridge.here);
        At pos = request.has("pos") && request.get("pos").isJsonArray() && !op.equals("portal") ? At.of(request.getAsJsonArray("pos")) : null;
        int x = pos == null ? 0 : pos.x();
        int y = pos == null ? 0 : pos.y();
        int z = pos == null ? 0 : pos.z();
        State state = request.has("state") && request.get("state").isJsonPrimitive() ? Names.state(request.get("state").getAsString()) : null;
        switch (op) {
            case "placed" -> {
                world.getTileEntity(x, y, z);
                BridgePlayer player = player(request);
                Names.Kind kind = Names.kind(request.get("item").getAsString());
                if (player != null && kind != null) {
                    state.block.onBlockPlacedBy(world, x, y, z, player, new ItemStack(kind.item(), request.has("count") ? request.get("count").getAsInt() : 1, kind.damage()));
                    state.block.onPostBlockPlaced(world, x, y, z, world.getBlockMetadata(x, y, z));
                }
                done.addProperty("state", Names.of(world.state(pos)));
            }
            case "use", "use_item" -> {
                BridgePlayer player = player(request);
                ItemStack held = player.getCurrentEquippedItem();
                boolean skip = off(request) || player.isSneaking() && held != null && !held.getItem().doesSneakBypassUse(world, x, y, z, player);
                float[] hit = hit(request);
                if (!skip) {
                    Client.half(player, (there, mine) -> state.block.onBlockActivated(there, x, y, z, mine, face(request), hit[0], hit[1], hit[2]));
                }
                boolean used = !skip && state.block.onBlockActivated(world, x, y, z, player, face(request), hit[0], hit[1], hit[2]);
                done.addProperty("result", used ? "success" : "pass");
            }
            case "commands" -> commands(done);
            case "command" -> command(request, player(request));
            case "died" -> Neighbours.died(world, player(request), request, done);
            case "click" -> click(request, done, world, pos);
            case "item" -> {
                BridgePlayer player = player(request);
                if (off(request)) {
                    done.addProperty("result", "pass"); // this game has no second hand
                    return;
                }
                Neighbours.load(world, request.getAsJsonArray("entities"));
                try {
                    Items.act(request, done, player, world, pos == null ? new At((int) Math.floor(player.posX), (int) Math.floor(player.posY), (int) Math.floor(player.posZ)) : pos,
                            face(request), hit(request));
                    done.add("entities", Neighbours.changes());
                } finally {
                    Neighbours.clear();
                }
            }
            case "bonemeal_target" -> done.addProperty("valid", state.block instanceof IGrowable plant && plant.canFertilize(world, x, y, z, false));
            case "bonemeal_success" -> done.addProperty("success", state.block instanceof IGrowable plant && plant.shouldFertilize(world, RANDOM, x, y, z));
            case "bonemeal" -> {
                if (state.block instanceof IGrowable plant) {
                    plant.fertilize(world, RANDOM, x, y, z);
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
            case "shape" -> done.addProperty("state", Names.of(state));
            case "storage" -> Storages.answer(world, request, done, world.getTileEntity(x, y, z));
            case "neighbor" -> {
                for (int[] side : SIDES) {
                    Storages.gone(x + side[0], y + side[1], z + side[2]);
                }
                state.block.onNeighborBlockChange(world, x, y, z, Names.block(request.get("changed").getAsString()));
                for (int[] side : SIDES) {
                    state.block.onNeighborChange(world, x, y, z, x + side[0], y + side[1], z + side[2]);
                }
            }
            case "rules" -> request.getAsJsonObject("rules").entrySet().forEach(e -> {
                String rule = OLD_RULES.get(e.getKey());
                if (rule != null) {
                    BridgeServer.worlds().forEach(w -> w.getGameRules().setOrCreateGameRule(rule, e.getValue().getAsString()));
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
            case "chunk" -> Dimensions.chunk(request, done);
            case "biomes" -> Dimensions.biomes(request, done);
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
            case "structure", "piece", "portal", "item_layers" -> {
                // shortcut: this game makes none of these yet; see docs/known-bugs.md
            }
            default -> throw new IllegalArgumentException("unknown op " + op);
        }
    }

    /** By this game's numbers for them. */
    static final int[][] SIDES = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};

    private static final java.util.Map<String, String> OLD_RULES = java.util.Map.of("minecraft:mob_griefing", "mobGriefing", "minecraft:keep_inventory", "keepInventory",
            "minecraft:spawn_mobs", "doMobSpawning", "minecraft:mob_drops", "doMobLoot", "minecraft:block_drops", "doTileDrops", "minecraft:advance_time", "doDaylightCycle",
            "minecraft:entity_drops", "doEntityDrops", "minecraft:natural_health_regeneration", "naturalRegeneration", "minecraft:advance_weather", "doWeatherCycle");

    private static void click(JsonObject request, JsonObject done, BridgeWorld world, At pos) {
        BridgePlayer player = player(request);
        String kind = request.get("kind").getAsString();
        String result = "pass";
        if (off(request)) {
            done.addProperty("result", result);
            return;
        }
        ItemStack held = player.getCurrentEquippedItem();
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
                switch (kind) {
                    case "item_hurt" -> {
                        if (held != null && entity instanceof EntityLivingBase living) {
                            held.getItem().hitEntity(held, living, player);
                        }
                    }
                    case "item_entity" -> {
                        if (held != null && entity instanceof EntityLivingBase living && held.interactWithEntity(player, living)) {
                            result = "success";
                        }
                    }
                    case "attack_entity" -> {
                        if (MinecraftForge.EVENT_BUS.post(new AttackEntityEvent(player, entity)) || held != null && held.getItem().onLeftClickEntity(held, player, entity)) {
                            result = "fail";
                        }
                    }
                    default -> {
                        if (Creatures.twin(id) == entity) {
                            result = player.interactWith(entity) ? "success" : "pass";
                        } else if (MinecraftForge.EVENT_BUS.post(new net.minecraftforge.event.entity.player.EntityInteractEvent(player, entity))) {
                            result = "fail";
                        }
                    }
                }
                done.addProperty("result", result);
                done.add("entities", Neighbours.changes());
            } finally {
                Neighbours.clear();
            }
            return;
        }
        switch (kind) {
            case "use_item" -> result = ForgeEventFactory.onPlayerInteract(player, PlayerInteractEvent.Action.RIGHT_CLICK_AIR, 0, 0, 0, -1, world).useItem == Event.Result.DENY ? "fail" : "pass";
            case "attack_block" -> {
                if (ForgeEventFactory.onPlayerInteract(player, PlayerInteractEvent.Action.LEFT_CLICK_BLOCK, pos.x(), pos.y(), pos.z(), face(request), world).isCanceled()) {
                    result = "fail";
                } else {
                    world.getBlock(pos.x(), pos.y(), pos.z()).onBlockClicked(world, pos.x(), pos.y(), pos.z(), player);
                }
            }
            case "break_block" -> {
                boolean kept = ForgeHooks.onBlockBreakEvent(world, player.theItemInWorldManager.getGameType(), player, pos.x(), pos.y(), pos.z()).isCanceled();
                result = kept || held != null && held.getItem().onBlockStartBreak(held, pos.x(), pos.y(), pos.z(), player) ? "fail" : "pass";
            }
            default -> {
                PlayerInteractEvent event = ForgeEventFactory.onPlayerInteract(player, PlayerInteractEvent.Action.RIGHT_CLICK_BLOCK, pos.x(), pos.y(), pos.z(), face(request), world);
                result = event.isCanceled() || event.useBlock == Event.Result.DENY ? "fail" : "pass";
            }
        }
        done.addProperty("result", result);
    }

    /** A server tick of one dimension: its creatures, block entities and players, and the client's tick after it. */
    /** The mods' blocks whose scheduled or random tick came, where the block still stands. */
    private static void blockTicks(JsonObject request, BridgeWorld world) {
        for (JsonElement e : list(request, "block_ticks")) {
            JsonObject tick = e.getAsJsonObject();
            try {
                At pos = At.of(tick.getAsJsonArray("pos"));
                State state = world.state(pos);
                if (state.block == Names.state(tick.get("state").getAsString()).block) {
                    state.block.updateTick(world, pos.x(), pos.y(), pos.z(), RANDOM);
                }
            } catch (RuntimeException | LinkageError failed) {
                Bridge.problem(failed);
            }
        }
    }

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
            BridgeServer.current.setDifficultyForAllWorlds(net.minecraft.world.EnumDifficulty.getDifficultyEnum(request.get("difficulty").getAsInt()));
            world.difficultySetting = net.minecraft.world.EnumDifficulty.getDifficultyEnum(request.get("difficulty").getAsInt());
        }
        world.keep(list(request, "changed"), list(request, "unloaded"));
        Neighbours.load(world, request.getAsJsonArray("entities"));
        try {
            world.moved(request);
            if (request.has("server_start") && request.get("server_start").getAsBoolean()) {
                FMLCommonHandler.instance().onPreServerTick();
            }
            FMLCommonHandler.instance().onPreWorldTick(world);
            blockTicks(request, world);
            Creatures.tick(world, request, done);
            Neighbours.tick(world);
            List<At> made = new ArrayList<>();
            list(request, "made_block_entities").forEach(p -> made.add(At.of(p.getAsJsonArray())));
            world.tickTiles(made, players);
            for (BridgePlayer player : players) {
                player.tick();
            }
            world.func_147488_Z();
            FMLCommonHandler.instance().onPostWorldTick(world);
            BridgeServer.settle();
            Client.tick(world, request, done, players);
            if (request.has("server_end") && request.get("server_end").getAsBoolean()) {
                FMLCommonHandler.instance().onPostServerTick();
                BridgeServer.current.tickCounter++;
            }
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
    /** The commands the mods added, for Horizon to offer: these read their own arguments. */
    private static void commands(JsonObject done) {
        com.google.gson.JsonArray out = new com.google.gson.JsonArray();
        for (Object value : new HashSet<Object>(BridgeServer.current.getCommandManager().getCommands().values())) {
            net.minecraft.command.ICommand command = (net.minecraft.command.ICommand) value;
            if (command.getClass().getName().startsWith("net.minecraft.command.")) {
                continue;
            }
            int[] level = {0};
            // Asks for the level by being asked for it.
            net.minecraft.command.ICommandSender asker = (net.minecraft.command.ICommandSender) java.lang.reflect.Proxy.newProxyInstance(
                    Ops.class.getClassLoader(), new Class<?>[] {net.minecraft.command.ICommandSender.class}, (proxy, method, args) -> {
                        if (method.getReturnType() == boolean.class && args != null && args.length == 2) {
                            level[0] = (Integer) args[0];
                            return true;
                        }
                        return null;
                    });
            try {
                if (!command.canCommandSenderUseCommand(asker)) {
                    level[0] = 4;
                }
            } catch (RuntimeException e) {
                level[0] = 4; // a rule of its own that wants a player: asked again as it runs
            }
            JsonObject one = new JsonObject();
            one.addProperty("name", command.getCommandName());
            one.addProperty("level", level[0]);
            com.google.gson.JsonArray usages = new com.google.gson.JsonArray();
            java.util.List<String> names = new java.util.ArrayList<>();
            names.add(command.getCommandName());
            if (command.getCommandAliases() != null) {
                for (Object alias : command.getCommandAliases()) {
                    names.add((String) alias);
                }
            }
            for (String name : new java.util.LinkedHashSet<>(names)) {
                usages.add(new com.google.gson.JsonPrimitive(name));
                usages.add(new com.google.gson.JsonPrimitive(name + " <arguments:text>"));
            }
            one.add("usages", usages);
            out.add(one);
        }
        done.add("commands", out);
    }

    private static void command(JsonObject request, BridgePlayer player) {
        if (player == null) {
            BridgeServer.current.getCommandManager().executeCommand(BridgeServer.current, request.get("line").getAsString());
            return;
        }
        player.commandLevel = request.get("level").getAsInt();
        try {
            BridgeServer.current.getCommandManager().executeCommand(player, request.get("line").getAsString());
        } finally {
            player.commandLevel = 0;
        }
    }

    private static BridgePlayer player(JsonObject request) {
        if (!(request.get("player") instanceof JsonObject told)) {
            return null;
        }
        BridgePlayer player = BridgeServer.player(UUID.fromString(told.get("uuid").getAsString()), told.has("name") ? told.get("name").getAsString() : "Player", BridgeServer.world(Bridge.here));
        player.told(told);
        Client.holds(player);
        return player;
    }

    private static boolean off(JsonObject request) {
        return request.has("hand") && "off".equals(request.get("hand").getAsString());
    }

    /** Where the block was hit, from its corner. */
    private static float[] hit(JsonObject request) {
        if (!(request.get("hit") instanceof JsonArray h) || !(request.get("pos") instanceof JsonArray p)) {
            return new float[] {0.5f, 0.5f, 0.5f};
        }
        float[] out = new float[3];
        for (int i = 0; i < 3; i++) {
            out[i] = (float) (h.get(i).getAsDouble() - p.get(i).getAsInt());
        }
        return out;
    }

    private static int face(JsonObject request) {
        if (request.get("face") instanceof JsonArray f) {
            for (int i = 0; i < 6; i++) {
                if (f.get(0).getAsInt() == SIDES[i][0] && f.get(1).getAsInt() == SIDES[i][1] && f.get(2).getAsInt() == SIDES[i][2]) {
                    return i;
                }
            }
        }
        return 1;
    }

    /** A section of Horizon's world; null where its chunk is not loaded. */
    static ExtendedBlockStorage section(BridgeWorld world, int x, int y, int z) {
        ExtendedBlockStorage section = new ExtendedBlockStorage(y << 4, true);
        if (Bridge.alone()) {
            return section;
        }
        JsonObject q = Bridge.question(world, "section");
        q.add("at", Bridge.array(x, y, z));
        JsonObject answer = Bridge.ask(q);
        if (!(answer.get("palette") instanceof JsonArray palette) || answer.get("data").getAsString().length() != 4096 && palette.size() != 1) {
            return null;
        }
        String data = answer.get("data").getAsString();
        State[] states = new State[palette.size()];
        boolean empty = true;
        if (Generation.writes != null && palette.size() == 1 && palette.get(0).isJsonNull()) {
            return Dimensions.unseen(world, x, y, z);
        }
        for (int i = 0; i < states.length; i++) {
            states[i] = palette.get(i).isJsonNull() ? State.AIR : Names.state(palette.get(i).getAsString());
            empty &= states[i] == State.AIR;
        }
        for (int i = 0; i < 4096 && !empty; i++) {
            State state = states[data.isEmpty() ? 0 : data.charAt(i) - 0x100];
            if (state != State.AIR) {
                section.setExtBlockID(i & 15, i >> 8, i >> 4 & 15, state.block);
                section.setExtBlockMetadata(i & 15, i >> 8, i >> 4 & 15, state.meta);
            }
        }
        return section;
    }

    /** The block there as Horizon has it, in its own words; null where its chunk is not loaded. */
    static String get(BridgeWorld world, At pos) {
        if (Bridge.alone()) {
            return null;
        }
        JsonObject q = Bridge.question(world, "get");
        q.add("pos", pos.json());
        JsonElement state = Bridge.ask(q).get("state");
        return state == null || state.isJsonNull() ? null : state.getAsString();
    }

    static boolean set(BridgeWorld world, At pos, State state, int flags) {
        if (Generation.writes != null) {
            Generation.write(pos, state);
            return true;
        }
        if (Bridge.alone()) {
            return true;
        }
        JsonObject q = Bridge.question(world, "set");
        q.add("pos", pos.json());
        q.addProperty("state", Names.of(state));
        q.addProperty("flags", flags);
        JsonElement ok = Bridge.ask(q).get("ok");
        return ok != null && ok.getAsBoolean();
    }

    static int[] light(BridgeWorld world, At pos) {
        return Lights.at(world, pos.x(), pos.y(), pos.z());
    }

    /** The first free height of a chunk's columns, x fastest; null where Horizon cannot say. */
    static int[] heights(BridgeWorld world, int x, int z) {
        if (Bridge.alone()) {
            return null;
        }
        JsonObject q = Bridge.question(world, "height");
        q.addProperty("kind", "MOTION_BLOCKING");
        q.addProperty("x", x << 4);
        q.addProperty("z", z << 4);
        if (!(Bridge.ask(q).get("all") instanceof JsonArray all)) {
            return null;
        }
        int[] out = new int[256];
        for (int i = 0; i < 256; i++) {
            out[i] = Math.max(0, Math.min(255, all.get(i).getAsInt()));
        }
        return out;
    }

    /** What Horizon's block entity holds, as 26.3 writes it; null where there is none. */
    static NBTTagCompound blockEntity(BridgeWorld world, At pos) {
        if (Generation.writes != null) {
            return null; // the block is not in the world yet
        }
        if (Bridge.alone()) {
            return null;
        }
        JsonObject q = Bridge.question(world, "block_entity");
        q.add("pos", pos.json());
        JsonElement nbt = Bridge.ask(q).get("nbt");
        return nbt != null && nbt.isJsonObject() ? (NBTTagCompound) Snbt.tag(nbt) : null;
    }

    static void schedule(BridgeWorld world, At pos, Block block, int delay) {
        if (Generation.writes != null) {
            return;
        }
        if (!Bridge.alone()) {
            JsonObject q = Bridge.question(world, "tick");
            q.add("pos", pos.json());
            q.addProperty("kind", "block");
            String id = Names.of(State.of(block, 0));
            q.addProperty("id", id.indexOf('[') < 0 ? id : id.substring(0, id.indexOf('[')));
            q.addProperty("delay", delay);
            Bridge.ask(q);
        }
    }
}
