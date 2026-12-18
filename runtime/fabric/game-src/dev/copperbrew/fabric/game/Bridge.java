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

    private final BufferedReader in;
    private final PrintStream out;
    private final BridgeLevel level;
    private final BridgeServer server;
    private final List<String> notes = new ArrayList<>();
    private final JsonArray toPlayers = new JsonArray();
    private final java.util.Map<java.util.UUID, BridgePlayer> players = new java.util.HashMap<>();

    private Bridge(InputStream in, PrintStream out) throws Exception {
        this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        this.out = out;
        var lookup = HorizonExport.bindComponents(new ArrayList<>());
        this.level = BridgeLevel.create(this);
        String folder = System.getProperty("copperbrew.bridge.data",
                System.getProperty("copperbrew.gameDir", ".") + "/copperbrew-bridge");
        this.server = BridgeServer.create(this, level, java.nio.file.Path.of(folder), lookup);
    }

    /** Serves Horizon until stdin closes. */
    public static void serve(InputStream in, PrintStream out) throws Exception {
        Bridge bridge = new Bridge(in, out);
        bridge.send(object("ready", true));
        String line;
        while ((line = bridge.in.readLine()) != null) {
            if (!line.isBlank()) {
                bridge.handle(JsonParser.parseString(line).getAsJsonObject());
            }
        }
    }

    private void handle(JsonObject request) {
        notes.clear();
        while (!toPlayers.isEmpty()) {
            toPlayers.remove(0);
        }
        JsonObject done = object("done", true);
        try {
            String op = request.get("op").getAsString();
            switch (op) {
                case "placed" -> placed(request, done);
                case "use" -> use(request, done);
                case "ping" -> done.addProperty("pong", true);
                default -> throw new IllegalArgumentException("unknown op " + op);
            }
        } catch (Throwable e) {
            StringWriter trace = new StringWriter();
            e.printStackTrace(new PrintWriter(trace));
            done.addProperty("error", e.toString());
            done.addProperty("trace", trace.toString());
        }
        try {
            server.save();
        } catch (RuntimeException e) {
            done.addProperty("save_error", e.toString());
        }
        JsonArray notesOut = new JsonArray();
        notes.forEach(notesOut::add);
        done.add("notes", notesOut);
        done.add("players", toPlayers.deepCopy());
        send(done);
    }

    /** A block item placed its block: the block's {@code setPlacedBy}, as {@code BlockItem.place} calls it. */
    private void placed(JsonObject request, JsonObject done) {
        BlockPos pos = pos(request.getAsJsonArray("pos"));
        BlockState state = parse(request.get("state").getAsString());
        ItemStack stack = stack(request);
        state.getBlock().setPlacedBy(level, pos, state, player(request), stack);
        done.addProperty("state", BlockStateParser.serialize(level.getBlockState(pos)));
    }

    /** A player used the block with an empty hand: the block's {@code useWithoutItem}. */
    private void use(JsonObject request, JsonObject done) {
        BlockPos pos = pos(request.getAsJsonArray("pos"));
        BlockState state = parse(request.get("state").getAsString());
        BlockHitResult hit = new BlockHitResult(net.minecraft.world.phys.Vec3.atCenterOf(pos), net.minecraft.core.Direction.UP, pos, false);
        InteractionResult result = state.useWithoutItem(level, player(request), hit);
        done.addProperty("result", result instanceof InteractionResult.Success ? "success"
                : result instanceof InteractionResult.Fail ? "fail"
                : result instanceof InteractionResult.Pass ? "pass" : "try_empty_hand");
    }

    /** The player a request names ({@code "player":{"uuid","name","pos","sneaking","creative"}}), or null. */
    private BridgePlayer player(JsonObject request) {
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
            return made;
        });
        JsonArray at = o.getAsJsonArray("pos");
        net.minecraft.world.phys.Vec3 position = at == null ? net.minecraft.world.phys.Vec3.ZERO
                : new net.minecraft.world.phys.Vec3(at.get(0).getAsDouble(), at.get(1).getAsDouble(), at.get(2).getAsDouble());
        player.update(position, o.has("sneaking") && o.get("sneaking").getAsBoolean(),
                o.has("creative") && o.get("creative").getAsBoolean());
        return player;
    }

    /** A message a mod sends a player: Horizon shows it. */
    void tell(BridgePlayer player, String kind, net.minecraft.network.chat.Component message) {
        JsonObject m = object("player", player.getUUID());
        m.addProperty("kind", kind);
        m.add("text", text(message));
        toPlayers.add(m);
    }

    /** A mod opens a menu for a player: recorded until the bridge can show mods' screens in Horizon. */
    java.util.OptionalInt openMenu(BridgePlayer player, net.minecraft.world.MenuProvider provider) {
        JsonObject m = object("player", player.getUUID());
        m.addProperty("kind", "menu");
        m.add("text", text(provider.getDisplayName()));
        m.addProperty("provider", provider.getClass().getName());
        toPlayers.add(m);
        return java.util.OptionalInt.empty();
    }

    /**
     * A text as Horizon builds one: {@code {"translate":key,"with":[...]}} or {@code {"text":...}},
     * then {@code "extra"}. Horizon translates with the mods' own language files (its jar layers).
     */
    private static JsonObject text(net.minecraft.network.chat.Component c) {
        JsonObject o = new JsonObject();
        if (c.getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents t) {
            o.addProperty("translate", t.getKey());
            JsonArray with = new JsonArray();
            for (Object arg : t.getArgs()) {
                with.add(arg instanceof net.minecraft.network.chat.Component a ? text(a) : plain(String.valueOf(arg)));
            }
            o.add("with", with);
        } else {
            StringBuilder own = new StringBuilder();
            c.getContents().visit(part -> {
                own.append(part);
                return java.util.Optional.empty();
            });
            o.addProperty("text", own.toString());
        }
        if (!c.getSiblings().isEmpty()) {
            JsonArray extra = new JsonArray();
            c.getSiblings().forEach(s -> extra.add(text(s)));
            o.add("extra", extra);
        }
        return o;
    }

    private static JsonObject plain(String s) {
        JsonObject o = new JsonObject();
        o.addProperty("text", s);
        return o;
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

    boolean setBlock(BlockPos pos, BlockState state, int flags) {
        JsonObject q = object("q", "set");
        q.add("pos", pos(pos));
        q.addProperty("state", BlockStateParser.serialize(state));
        q.addProperty("flags", flags);
        notes.add("set " + pos.toShortString() + " " + BlockStateParser.serialize(state));
        JsonElement ok = ask(q).get("ok");
        return ok != null && ok.getAsBoolean();
    }

    MinecraftServer server() {
        return server;
    }

    void note(String what) {
        notes.add(what);
    }

    private JsonObject ask(JsonObject question) {
        send(question);
        try {
            String line = in.readLine();
            if (line == null) {
                throw new IllegalStateException("Horizon closed the bridge");
            }
            return JsonParser.parseString(line).getAsJsonObject();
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
            throw new IllegalArgumentException("not a block state Minecraft knows: " + state, e);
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

    private static BlockPos pos(JsonArray a) {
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
