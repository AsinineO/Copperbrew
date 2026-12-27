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
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.WorldServer;

/**
 * The Java end of the bridge to Horizon, as {@code dev.copperbrew.fabric.game.Bridge} describes it: a JSON
 * object a line; requests come in, and questions about the world go out while one is served. What each
 * request does is in this game's {@code Ops}.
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
    /** The dimension the request is about: a question about another names it. */
    static String here = "minecraft:overworld";
    private static long saved;

    /** Serves Horizon until it closes the bridge. */
    /** The game's class loader keeps the file of every class it read, hundreds of megabytes; one asked for again is read again. */
    private static void forgetClassFiles() {
        ClassLoader loader = Bridge.class.getClassLoader();
        try {
            java.lang.reflect.Field files = loader.getClass().getDeclaredField("resourceCache");
            files.setAccessible(true);
            ((java.util.Map<?, ?>) files.get(loader)).clear();
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("Copperbrew: class files kept in memory: " + e);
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

    static void serve() throws IOException {
        in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        JsonObject ready = new JsonObject();
        ready.addProperty("ready", true);
        forgetClassFiles();
        tidy();
        send(ready);
        String line;
        long tidyAt = Long.MAX_VALUE;
        while ((line = in.readLine()) != null) {
            if (!line.trim().isEmpty()) {
                JsonObject request = new JsonParser().parse(line).getAsJsonObject();
                handle(request);
                // Entering a world leaves as much unused again: given back once its land has come, and later when
                // much has gathered. A collection stops this Java for half a second, so not often.
                if (request.get("op").getAsString().equals("world")) {
                    tidyAt = System.nanoTime() + 40_000_000_000L;
                } else if (tidyAt != Long.MAX_VALUE && System.nanoTime() - tidyAt > 0) {
                    tidyAt = System.nanoTime() + 600_000_000_000L;
                    if (Runtime.getRuntime().freeMemory() > 400L << 20) {
                        tidy();
                    }
                }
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
            Ops.run(op, request, done);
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
                    if (one.getTagList("tiles", 10).tagCount() > 0) {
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
        // Requests about blocks alone come many a tick: what became of the players is told with the next other one.
        for (BridgePlayer player : BLOCKS_ONLY.contains(op) ? Collections.<BridgePlayer>emptyList() : BridgeServer.players()) {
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
        Lights.BOXES.wanted(done);
        done.add("players", Neighbours.settled(toPlayers));
        here = outer;
        BridgeWorld.kept = ticking;
        BridgeWorld.epoch++;
        send(done);
    }

    private static final Set<String> BLOCKS_ONLY = new HashSet<>(java.util.Arrays.asList("shape", "neighbor", "feature", "piece", "chunk", "structure"));

    static JsonArray array(double... values) {
        JsonArray out = new JsonArray();
        for (double v : values) {
            out.add(v == Math.rint(v) && Math.abs(v) < 1e9 ? new JsonPrimitive((int) v) : new JsonPrimitive(v));
        }
        return out;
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

    static void sound(String dimension, String sound, String category, double x, double y, double z, float volume, float pitch) {
        JsonObject m = tell("sound");
        m.addProperty("dim", dimension);
        m.addProperty("sound", sound);
        m.addProperty("source", category);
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

    static JsonObject question(BridgeWorld world, String q) {
        JsonObject o = new JsonObject();
        o.addProperty("q", q);
        if (!world.name.equals(here)) {
            o.addProperty("dim", world.name);
        }
        return o;
    }

    /** Whether there is a Horizon to ask: not while the mods are only read for the export. */
    static boolean alone() {
        return in == null;
    }

    static JsonObject ask(JsonObject question) {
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

    static JsonElement orNull(String text) {
        return text == null ? JsonNull.INSTANCE : new JsonPrimitive(text);
    }
}
