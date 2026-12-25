package dev.copperbrew.fabric.game;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Between this game's way of writing blocks and items and 26.3's, in which Horizon speaks: forward
 * by 26.3's own world upgrader ({@code dev.copperbrew.later.Fixes}, on the class path
 * {@code -Dcopperbrew.later}); back by the names that upgrader changed, leaving out what this game
 * does not know. What was left out is not lost: a stack that comes back as it was gets its first form.
 */
final class Later {
    private static final int FROM = net.minecraft.SharedConstants.getCurrentVersion().getDataVersion().getVersion();
    private static final Fix SNBT;
    private static final Fix JSON;

    private interface Fix {
        String of(String type, String value) throws Throwable;
    }

    static {
        String path = System.getProperty("copperbrew.later");
        String newer = System.getProperty("copperbrew.later.java");
        try {
            if (newer != null) { // this game's own Java is too old for 26.3's classes: they run beside it
                Beside beside = new Beside(newer, path);
                SNBT = (type, value) -> beside.ask("snbt", type, value);
                JSON = (type, value) -> beside.ask("json", type, value);
            } else {
                List<URL> urls = new ArrayList<>();
                for (String jar : path.split(File.pathSeparator)) {
                    urls.add(new File(jar).toURI().toURL());
                }
                Class<?> fixes = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader())
                        .loadClass("dev.copperbrew.later.Fixes");
                MethodType type = MethodType.methodType(String.class, String.class, String.class, int.class);
                MethodHandle snbt = MethodHandles.publicLookup().findStatic(fixes, "snbt", type);
                MethodHandle json = MethodHandles.publicLookup().findStatic(fixes, "json", type);
                SNBT = (kind, value) -> (String) snbt.invokeExact(kind, value, FROM);
                JSON = (kind, value) -> (String) json.invokeExact(kind, value, FROM);
            }
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private Later() {
    }

    /**
     * The upgrader as a process: a Minecraft of half a gigabyte, seldom asked once a world is open, so
     * started when needed and ended after a minute without a question.
     */
    private static final class Beside {
        private final String newer;
        private final String path;
        private Process process;
        private java.io.BufferedReader in;
        private java.io.Writer out;
        private long used;

        Beside(String newer, String path) {
            this.newer = newer;
            this.path = path;
            Thread idle = new Thread(() -> {
                while (true) {
                    try {
                        Thread.sleep(20_000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    synchronized (this) {
                        if (process != null && System.nanoTime() - used > 60_000_000_000L) {
                            process.destroy();
                            process = null;
                        }
                    }
                }
            }, "upgrader's end");
            idle.setDaemon(true);
            idle.start();
        }

        synchronized String ask(String what, String type, String value) throws java.io.IOException {
            if (process == null || !process.isAlive()) {
                process = new ProcessBuilder(newer, "-Xmx1g", "-XX:+UseCompactObjectHeaders", "-XX:+UseSerialGC", "-Xms16m", "-XX:TieredStopAtLevel=1", "-cp", path, "dev.copperbrew.later.Fixes")
                        .redirectError(ProcessBuilder.Redirect.INHERIT).start(); // ends when this game does, with its input
                in = new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
                out = new java.io.OutputStreamWriter(process.getOutputStream(), java.nio.charset.StandardCharsets.UTF_8);
            }
            used = System.nanoTime();
            out.write(what + "\t" + type + "\t" + FROM + "\t" + value.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r") + "\n");
            out.flush();
            return read(in.readLine());
        }
    }

    private static String read(String line) throws java.io.IOException {
        if (line == null || line.startsWith("-")) {
            throw new java.io.IOException(line == null ? "the converter stopped" : line.substring(1));
        }
        StringBuilder answer = new StringBuilder();
        for (int i = 1; i < line.length(); i++) {
            char c = line.charAt(i);
            answer.append(c != '\\' ? c : (c = line.charAt(++i)) == 'n' ? '\n' : c == 'r' ? '\r' : c);
        }
        return answer.toString();
    }

    /** Its last answers: the same stacks and blocks are asked about again and again. */
    private static final Map<String, String> ANSWERS = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 4096;
        }
    });

    private static String fix(Fix how, String type, String value) {
        String asked = (how == SNBT ? "s" : "j") + type + value;
        String known = ANSWERS.get(asked);
        if (known == null) {
            known = fixed(how, type, value);
            if (asked.length() < 2000) {
                ANSWERS.put(asked, known);
            }
        }
        return known;
    }

    private static String fixed(Fix how, String type, String value) {
        // Minecraft's own conversion leaves the names of the components a stack is without.
        value = value.replace("!minecraft:fire_resistant", "!minecraft:damage_resistant").replaceAll("!minecraft:hide_(additional_)?tooltip", "!minecraft:tooltip_display");
        try {
            return how.of(type, value);
        } catch (Throwable e) {
            System.err.println("Copperbrew: " + value + " stays as it is: " + e);
            return value;
        }
    }

    // --- names ---

    /** What 26.3 calls this game's blocks and items that it calls something else, and back. */
    private static final Map<String, String> BLOCKS = renamed("BLOCK_NAME", BuiltInRegistries.BLOCK);
    private static final Map<String, String> ITEMS = renamed("ITEM_NAME", BuiltInRegistries.ITEM);
    private static final Map<String, String> OLD_BLOCKS = back(BLOCKS);
    private static final Map<String, String> OLD_ITEMS = back(ITEMS);

    private static Map<String, String> renamed(String type, Registry<?> registry) {
        Map<String, String> found = new HashMap<>();
        for (var id : registry.keySet()) {
            if (id.getNamespace().equals("minecraft")) {
                String now = JsonParser.parseString(fix(JSON, type, "\"" + id + "\"")).getAsString();
                if (!now.equals(id.toString())) {
                    found.put(id.toString(), now);
                }
            }
        }
        return found;
    }

    private static Map<String, String> back(Map<String, String> names) {
        Map<String, String> back = new HashMap<>();
        names.forEach((old, now) -> back.put(now, old));
        return back;
    }

    static String block(String id) {
        return BLOCKS.getOrDefault(id, id);
    }

    static String name(String kind, String id) {
        return switch (kind) {
            case "BLOCK" -> block(id);
            case "ITEM" -> item(id);
            default -> id;
        };
    }

    static String item(String id) {
        return ITEMS.getOrDefault(id, id);
    }

    // --- block states ---

    /** Horizon has "waterlogged" be yes or no; a mod's of other values (which fluid) goes by another name there. */
    private static final String WATERLOGGED = "waterlogged_kind";

    static String property(net.minecraft.world.level.block.state.properties.Property<?> property) {
        return property.getName().equals("waterlogged") && property.getValueClass() != Boolean.class ? WATERLOGGED : property.getName();
    }

    static String serialize(BlockState state) {
        String text = BlockStateParser.serialize(state).replaceAll("\\bwaterlogged=(?!true|false)", WATERLOGGED + "=");
        int end = text.indexOf('[');
        String id = end < 0 ? text : text.substring(0, end);
        return BLOCKS.containsKey(id) ? BLOCKS.get(id) + (end < 0 ? "" : text.substring(end)) : text;
    }

    /** A state Horizon names, under this game's name and with the properties its block has here. */
    static String earlier(String state) {
        state = state.replace(WATERLOGGED + "=", "waterlogged=");
        int end = state.indexOf('[');
        String id = end < 0 ? state : state.substring(0, end);
        String old = OLD_BLOCKS.getOrDefault(id, id);
        var key = net.minecraft.resources.ResourceLocation.tryParse(old);
        if (end < 0 || key == null || !BuiltInRegistries.BLOCK.containsKey(key)) {
            return end < 0 ? old : old + state.substring(end);
        }
        var definition = BuiltInRegistries.BLOCK.get(key).getStateDefinition();
        StringBuilder kept = new StringBuilder();
        for (String pair : state.substring(end + 1, state.length() - 1).split(",")) {
            String[] parts = pair.split("=", 2);
            var property = definition.getProperty(parts[0].trim());
            if (property != null && parts.length == 2 && property.getValue(parts[1].trim()).isPresent()) {
                kept.append(kept.isEmpty() ? "" : ",").append(pair);
            }
        }
        return kept.isEmpty() ? old : old + "[" + kept + "]";
    }

    // --- stacks ---

    /** Stacks as Horizon wrote them, by how this game writes them, both without their count. */
    private static final Map<String, CompoundTag> CAME = new ConcurrentHashMap<>();
    private static final Map<String, CompoundTag> MADE = new ConcurrentHashMap<>();

    private static String counted(CompoundTag plain, int count) {
        CompoundTag out = plain.copy();
        out.putInt("count", count);
        return out.toString();
    }

    /** One of this game's stacks as 26.3 writes it. */
    static String stack(Tag tag) {
        CompoundTag stack = ((CompoundTag) tag).copy();
        int count = Then.number(stack, "count", 1);
        stack.remove("count");
        String text = stack.toString();
        CompoundTag came = CAME.get(text);
        if (came != null) {
            return counted(came, count);
        }
        if (!stack.contains("components")) {
            stack.putString("id", item(stack.getString("id")));
            return counted(stack, count);
        }
        if (MADE.size() > 4096) {
            MADE.clear();
        }
        return counted(MADE.computeIfAbsent(text, t -> {
            stack.putInt("count", 1);
            try {
                return TagParser.parseTag(fix(SNBT, "ITEM_STACK", stack.toString()));
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
                return stack;
            }
        }), count);
    }

    /** A stack as Horizon wrote it, as this game reads it. */
    static CompoundTag earlier(CompoundTag stack) {
        CompoundTag old = stack.copy();
        old.putString("id", OLD_ITEMS.getOrDefault(old.getString("id"), old.getString("id")));
        if (old.get("components") instanceof CompoundTag components) {
            CompoundTag kept = new CompoundTag();
            for (String key : components.getAllKeys()) {
                Tag value = components.get(key);
                var id = net.minecraft.resources.ResourceLocation.tryParse(key.replaceFirst("^!", ""));
                if (id == null || !BuiltInRegistries.DATA_COMPONENT_TYPE.containsKey(id)) {
                    continue;
                }
                kept.put(key, switch (id.toString()) {
                    // Written as JSON in a string then.
                    case "minecraft:custom_name", "minecraft:item_name" -> text(value);
                    case "minecraft:lore" -> {
                        var lines = new net.minecraft.nbt.ListTag();
                        if (value instanceof net.minecraft.nbt.ListTag list) {
                            list.forEach(line -> lines.add(text(line)));
                        }
                        yield lines;
                    }
                    default -> value;
                });
            }
            if (kept.isEmpty()) {
                old.remove("components");
            } else {
                old.put("components", readable(kept));
            }
        }
        return old;
    }

    private static Tag text(Tag component) {
        return net.minecraft.nbt.StringTag.valueOf(component instanceof net.minecraft.nbt.StringTag plain
                ? new com.google.gson.JsonPrimitive(plain.getAsString()).toString()
                : net.minecraft.nbt.NbtOps.INSTANCE.convertTo(com.mojang.serialization.JsonOps.INSTANCE, component).toString());
    }

    /** The components this game can read; one written in a way it does not know would lose the whole stack. */
    private static CompoundTag readable(CompoundTag components) {
        var ops = HorizonExport.registries().createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE);
        for (String key : List.copyOf(components.getAllKeys())) {
            CompoundTag one = new CompoundTag();
            one.put(key, components.get(key));
            if (net.minecraft.core.component.DataComponentPatch.CODEC.parse(ops, one).isError()) {
                components.remove(key);
            }
        }
        return components;
    }

    /** Keeps how Horizon wrote a stack this game has now read, for when it goes back unchanged. */
    static void came(CompoundTag written, Tag here) {
        if (CAME.size() > 4096) {
            CAME.clear();
        }
        CompoundTag key = ((CompoundTag) here).copy();
        key.remove("count");
        CompoundTag value = written.copy();
        value.remove("count");
        CAME.put(key.toString(), value);
    }

    /** An item's components for the export, as 26.3 writes them. */
    static JsonObject components(net.minecraft.world.item.Item item, JsonObject components) {
        if (components.isEmpty()) {
            return components;
        }
        JsonObject stack = new JsonObject();
        stack.addProperty("id", BuiltInRegistries.ITEM.getKey(item).toString());
        stack.addProperty("count", 1);
        stack.add("components", components);
        JsonObject now = JsonParser.parseString(fix(JSON, "ITEM_STACK", stack.toString())).getAsJsonObject();
        return now.has("components") ? now.getAsJsonObject("components") : new JsonObject();
    }
}
