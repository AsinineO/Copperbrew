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

/** What each of Horizon's requests does in this game, and the questions about its world. */
final class Ops {
    private Ops() {
    }

    private static final Random RANDOM = new Random();

    /** Ops answered when no world is open. */
    private static final Set<String> ANY_TIME = new HashSet<>(java.util.Arrays.asList("ping", "save", "adopt", "rules", "tick", "render", "input", "server_end"));

    static void run(String op, JsonObject request, JsonObject done) throws Exception {
        if (op.equals("world")) {
            BridgeServer.open(new File(request.get("dir").getAsString(), Bridge.HELPER ? "1.12.2-helper" : "1.12.2"));
            return;
        }
        if (BridgeServer.current == null) {
            if (ANY_TIME.contains(op)) {
                return;
            }
            BridgeServer.open(new File(System.getProperty("copperbrew.bridge.data", "bridge")));
        }
        BridgeWorld world = BridgeServer.world(Bridge.here);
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
                if (!skip) {
                    Client.half(player, hand, (there, mine) -> state.getBlock().onBlockActivated(there, pos, state, mine, hand, face(request),
                            (float) (hit.x - pos.getX()), (float) (hit.y - pos.getY()), (float) (hit.z - pos.getZ())));
                }
                boolean used = !skip && state.getBlock().onBlockActivated(world, pos, state, player, hand, face(request),
                        (float) (hit.x - pos.getX()), (float) (hit.y - pos.getY()), (float) (hit.z - pos.getZ()));
                done.addProperty("result", used ? "success" : "pass");
            }
            case "commands" -> commands(done);
            case "command" -> command(request, player(request));
            case "died" -> Neighbours.died(world, player(request), request, done);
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
            case "shape" -> {
                world.pretend(pos(request.getAsJsonArray("neighbour_pos")), Names.state(request.get("neighbour").getAsString()));
                done.addProperty("state", Names.of(world.actual(pos, state)));
            }
            case "storage" -> Storages.answer(world, request, done, world.getTileEntity(pos));
            case "neighbor" -> {
                for (EnumFacing side : EnumFacing.values()) {
                    Storages.gone(pos.offset(side));
                }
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
    /** The mods' blocks whose scheduled or random tick came, where the block still stands. */
    private static void blockTicks(JsonObject request, BridgeWorld world) {
        for (JsonElement e : list(request, "block_ticks")) {
            JsonObject tick = e.getAsJsonObject();
            try {
                BlockPos pos = pos(tick.getAsJsonArray("pos"));
                IBlockState state = world.getBlockState(pos);
                if (state.getBlock() != Names.state(tick.get("state").getAsString()).getBlock()) {
                    continue;
                }
                if (tick.get("random").getAsBoolean()) {
                    state.getBlock().randomTick(world, pos, state, RANDOM);
                } else {
                    state.getBlock().updateTick(world, pos, state, RANDOM);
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
            blockTicks(request, world);
            Creatures.tick(world, request, done);
            Neighbours.tick(world);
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
                if (!command.checkPermission(BridgeServer.current, asker)) {
                    level[0] = 4;
                }
            } catch (RuntimeException e) {
                level[0] = 4; // a rule of its own that wants a player: asked again as it runs
            }
            JsonObject one = new JsonObject();
            one.addProperty("name", command.getName());
            one.addProperty("level", level[0]);
            com.google.gson.JsonArray usages = new com.google.gson.JsonArray();
            java.util.List<String> names = new java.util.ArrayList<>();
            names.add(command.getName());
            if (command.getAliases() != null) {
                for (Object alias : command.getAliases()) {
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

    static JsonArray array(BlockPos p) {
        return Bridge.array(p.getX(), p.getY(), p.getZ());
    }

    static void sound(String dimension, net.minecraft.util.SoundEvent sound, net.minecraft.util.SoundCategory category, double x, double y, double z, float volume, float pitch) {
        Bridge.sound(dimension, sound.getSoundName().toString(), category.getName(), x, y, z, volume, pitch);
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
        IBlockState[] states = new IBlockState[palette.size()];
        boolean empty = true;
        if (Generation.writes != null && palette.size() == 1 && palette.get(0).isJsonNull()) {
            return Dimensions.unseen(world, x, y, z);
        }
        for (int i = 0; i < states.length; i++) {
            states[i] = palette.get(i).isJsonNull() ? Blocks.AIR.getDefaultState() : Names.stored(Names.state(palette.get(i).getAsString()));
            empty &= states[i].getBlock() == Blocks.AIR;
        }
        for (int i = 0; i < 4096 && !empty; i++) {
            IBlockState state = states[data.isEmpty() ? 0 : data.charAt(i) - 0x100];
            if (state.getBlock() != Blocks.AIR) {
                section.set(i & 15, i >> 8, i >> 4 & 15, state);
            }
        }
        return section;
    }

    /** The block there as Horizon has it, in its own words; null where its chunk is not loaded. */
    static String get(BridgeWorld world, BlockPos pos) {
        if (Bridge.alone()) {
            return null;
        }
        JsonObject q = Bridge.question(world, "get");
        q.add("pos", array(pos));
        JsonElement state = Bridge.ask(q).get("state");
        return state == null || state.isJsonNull() ? null : state.getAsString();
    }

    static boolean set(BridgeWorld world, BlockPos pos, IBlockState state, int flags) {
        if (Generation.writes != null) {
            Generation.write(pos, state);
            return true;
        }
        if (Bridge.alone()) {
            return true;
        }
        JsonObject q = Bridge.question(world, "set");
        q.add("pos", array(pos));
        q.addProperty("state", Names.of(state));
        q.addProperty("flags", flags);
        JsonElement ok = Bridge.ask(q).get("ok");
        return ok != null && ok.getAsBoolean();
    }

    static int[] light(BridgeWorld world, BlockPos pos) {
        return Lights.at(world, pos.getX(), pos.getY(), pos.getZ());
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
    static NBTTagCompound blockEntity(BridgeWorld world, BlockPos pos) {
        if (Generation.writes != null) {
            return null; // the block is not in the world yet
        }
        if (Bridge.alone()) {
            return null;
        }
        JsonObject q = Bridge.question(world, "block_entity");
        q.add("pos", array(pos));
        JsonElement nbt = Bridge.ask(q).get("nbt");
        return nbt != null && nbt.isJsonObject() ? (NBTTagCompound) Neighbours.tag(nbt) : null;
    }

    static void schedule(BridgeWorld world, BlockPos pos, Block block, int delay) {
        if (Generation.writes != null) {
            return;
        }
        if (!Bridge.alone()) {
            JsonObject q = Bridge.question(world, "tick");
            q.add("pos", array(pos));
            q.addProperty("kind", "block");
            String id = Names.of(block.getDefaultState());
            q.addProperty("id", id.indexOf('[') < 0 ? id : id.substring(0, id.indexOf('[')));
            q.addProperty("delay", delay);
            Bridge.ask(q);
        }
    }
}
