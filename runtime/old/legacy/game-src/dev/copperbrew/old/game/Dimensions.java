package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

/**
 * The mods' own dimensions: Horizon keeps their chunks, whose terrain, biomes and what stands on it come from
 * the mod's own chunk generator. This game has no data for them, so the export writes what 26.3 would have.
 * {@code Lands} asks each version's own classes.
 *
 * <p>Each of its biomes is written anew, vanilla's too: 26.3's would add their own trees and ores.
 */
final class Dimensions {
    /** The feature that has a dimension's generator populate a chunk. */
    static final String FEATURE = "dimension";
    /** Chunks each generator has made the terrain of: what it keeps of them (where structures start) it populates by. */
    private static final Map<Object, Set<Long>> MADE = new IdentityHashMap<>();
    private static final Map<Integer, List<Land>> POSSIBLE = new HashMap<>();
    private static final Map<Integer, String> NAMES = new HashMap<>();

    /** A biome: its mod's name for it, or vanilla's old one; `grass` and `foliage` null where they are vanilla's. */
    record Land(Object biome, boolean vanilla, String mod, String name, float temperature, float downfall, boolean wet, int water, Integer grass, Integer foliage, List<Spawn> spawns) {
    }

    record Spawn(String category, String type, int weight, int least, int most) {
    }

    /** What a dimension's provider says of it. */
    record Sky(boolean light, boolean ceiling, double scale, float ambient, int logical, float clouds, boolean hot, boolean respawn, Integer fog, Integer sky) {
    }

    private Dimensions() {
    }

    static void clear() {
        MADE.clear();
        UNSEEN.clear();
        WILDS.clear();
    }

    /** Whether it is a mod's, not vanilla's or a stand-in for another engine's. */
    static boolean own(int dimension) {
        return (dimension < -1 || dimension > 1) && BridgeServer.name(dimension).equals(name(dimension));
    }

    /** Its name in Horizon: the mod's id and the name the mod gave its kind. */
    static String name(int dimension) {
        return NAMES.computeIfAbsent(dimension, k -> {
            String kind = Lands.kind(dimension);
            return Lands.mod(dimension) + ":" + Sprites.safe(kind.substring(kind.indexOf(':') + 1).replace(' ', '_'))
                    + (Lands.several(dimension) ? dimension < 0 ? "_m" + -dimension : "_" + dimension : "");
        });
    }

    /** The biomes it may have, in the order their numbers go by: the mod's, then vanilla's. */
    private static List<Land> possible(int dimension) {
        return POSSIBLE.computeIfAbsent(dimension, k -> {
            String mod = name(k).split(":")[0];
            List<Land> all = new ArrayList<>(Lands.biomes());
            all.removeIf(land -> !land.vanilla() && !land.mod().equals(mod));
            all.sort(java.util.Comparator.comparing(Land::vanilla).thenComparing(Land::name));
            return all;
        });
    }

    private static String name(String mod, Land land) {
        return mod + ":" + (land.vanilla() ? "was/" : "") + land.name();
    }

    // --- the export ---

    static JsonArray export(Export export, JsonArray features) {
        JsonArray all = new JsonArray();
        Set<String> written = new HashSet<>();
        for (int dimension : Lands.all()) {
            if (!own(dimension)) {
                continue;
            }
            String name = name(dimension);
            String mod = name.split(":")[0];
            String path = name.substring(mod.length() + 1);
            JsonArray biomes = new JsonArray();
            for (Land land : possible(dimension)) {
                String id = name(mod, land);
                biomes.add(new com.google.gson.JsonPrimitive(id));
                if (written.add(id)) {
                    export.file("data/" + mod + "/worldgen/biome/" + id.substring(mod.length() + 1) + ".json", biome(land));
                }
            }
            if (written.add(mod)) {
                JsonObject feature = new JsonObject();
                feature.addProperty("id", mod + ":code/" + FEATURE);
                feature.addProperty("step", "top_layer_modification");
                feature.add("biomes", biomes);
                features.add(feature);
            }
            JsonObject source = new JsonObject();
            source.addProperty("type", "minecraft:fixed");
            source.add("biome", biomes.get(0));
            JsonObject generator = new JsonObject();
            generator.addProperty("type", "copperbrew:code");
            generator.add("biome_source", source);
            JsonObject stem = new JsonObject();
            stem.addProperty("type", name);
            stem.add("generator", generator);
            export.file("data/" + mod + "/dimension/" + path + ".json", stem);
            export.file("data/" + mod + "/dimension_type/" + path + ".json", type(Lands.sky(BridgeServer.world(dimension))));
            JsonObject one = new JsonObject();
            one.addProperty("id", name);
            one.addProperty("min_y", 0);
            one.addProperty("height", 256);
            one.add("possible_biomes", biomes);
            all.add(one);
        }
        return all;
    }

    /** The start of the feature that decorates one of the mods' own biomes in the overworld. */
    static final String WILD = "wild/";
    private static final Map<String, Object> WILDS = new HashMap<>();

    /** The mods' biomes this game's own overworld has, by the names Horizon knows them by. */
    static Object wild(String name) {
        if (WILDS.isEmpty()) {
            for (Land land : Lands.biomes()) {
                WILDS.put(land.mod() + "/" + land.name(), land.biome());
            }
        }
        return WILDS.get(name);
    }

    /**
     * The mods' biomes in the overworld: this game's own layouts (each world type's, a mod's too) are asked
     * for widely spread places, which tells which biomes there are and how much of the land each has.
     */
    static JsonArray overworld(Export export, JsonArray features) {
        Map<Object, Double> shares = new IdentityHashMap<>();
        Lands.layouts(BridgeServer.world(0), layout -> {
            Map<Object, Integer> counts = new IdentityHashMap<>();
            int all = 0;
            for (int i = 0; i < 64; i++) {
                for (Object biome : layout.apply(i % 8 * 4000 - 16000, i / 8 * 4000 - 16000)) {
                    counts.merge(biome, 1, Integer::sum);
                    all++;
                }
            }
            for (Map.Entry<Object, Integer> one : counts.entrySet()) {
                shares.merge(one.getKey(), (double) one.getValue() / all, Math::max);
            }
        });
        JsonArray out = new JsonArray();
        for (Land land : Lands.biomes()) {
            Double share = shares.get(land.biome());
            if (share == null || land.vanilla()) {
                continue;
            }
            String id = land.mod() + ":" + WILD + land.name();
            JsonObject one = new JsonObject();
            one.addProperty("id", id);
            one.addProperty("share", share);
            one.addProperty("temperature", land.temperature());
            one.addProperty("downfall", land.downfall());
            one.addProperty("height", Lands.height(land.biome()));
            one.addProperty("top", Lands.ground(land.biome(), true));
            one.addProperty("filler", Lands.ground(land.biome(), false));
            out.add(one);
            export.file("data/" + land.mod() + "/worldgen/biome/" + WILD + land.name() + ".json", biome(land));
            JsonObject feature = new JsonObject();
            feature.addProperty("id", Export.namespace() + ":code/" + WILD + land.mod() + "/" + land.name());
            feature.addProperty("step", "top_layer_modification");
            JsonArray biomes = new JsonArray();
            biomes.add(new com.google.gson.JsonPrimitive(id));
            feature.add("biomes", biomes);
            features.add(feature);
        }
        return out;
    }

    private static JsonObject type(Sky sky) {
        JsonObject o = new JsonObject();
        o.addProperty("min_y", 0);
        o.addProperty("height", 256);
        o.addProperty("logical_height", Math.min(256, sky.logical() / 16 * 16));
        o.addProperty("has_skylight", sky.light());
        o.addProperty("has_ceiling", sky.ceiling());
        o.addProperty("has_ender_dragon_fight", false);
        o.addProperty("coordinate_scale", sky.scale());
        o.addProperty("ambient_light", Math.max(0, Math.min(1, sky.ambient())));
        o.addProperty("infiniburn", "#minecraft:infiniburn_overworld");
        o.addProperty("monster_spawn_block_light_limit", 0);
        o.addProperty("monster_spawn_light_level", 7);
        // shortcut: a sky that stands still or has hours of its own goes by the overworld's, until Horizon has clocks for them.
        o.addProperty("default_clock", "minecraft:overworld");
        o.addProperty("timelines", "#minecraft:in_overworld");
        JsonObject attributes = new JsonObject();
        attributes.addProperty("minecraft:visual/cloud_height", sky.clouds());
        attributes.addProperty("minecraft:gameplay/water_evaporates", sky.hot());
        JsonObject bed = new JsonObject();
        bed.addProperty("can_set_spawn", sky.respawn() ? "always" : "never");
        bed.addProperty("can_sleep", sky.respawn() ? "when_dark" : "never");
        attributes.add("minecraft:gameplay/bed_rule", bed);
        if (sky.fog() != null) {
            attributes.addProperty("minecraft:visual/fog_color", color(sky.fog()));
        }
        if (sky.sky() != null) {
            attributes.addProperty("minecraft:visual/sky_color", color(sky.sky()));
        }
        o.add("attributes", attributes);
        return o;
    }

    /** A colour the mod works out, or null when its code fails (one that needs a player there). */
    static Integer attempt(String what, java.util.function.Supplier<Integer> color) {
        try {
            return color.get();
        } catch (RuntimeException | LinkageError e) {
            Bridge.once(what, e);
            return null;
        }
    }

    private static String color(int rgb) {
        return String.format("#%06x", rgb & 0xFFFFFF);
    }

    private static JsonObject biome(Land land) {
        JsonObject o = new JsonObject();
        o.addProperty("temperature", land.temperature());
        o.addProperty("downfall", land.downfall());
        o.addProperty("has_precipitation", land.wet());
        o.add("carvers", new JsonArray());
        o.add("features", new JsonArray());
        JsonObject effects = new JsonObject();
        effects.addProperty("water_color", (land.water() & 0xFFFFFF) == 0xFFFFFF ? "#3f76e4" : color(land.water()));
        if (land.grass() != null) {
            effects.addProperty("grass_color", color(land.grass()));
        }
        if (land.foliage() != null) {
            effects.addProperty("foliage_color", color(land.foliage()));
        }
        o.add("effects", effects);
        JsonObject kinds = new JsonObject();
        for (Spawn spawn : land.spawns()) {
            JsonObject count = new JsonObject();
            count.addProperty("type", "minecraft:uniform");
            count.addProperty("min_inclusive", Math.max(1, spawn.least()));
            count.addProperty("max_inclusive", Math.max(1, Math.max(spawn.least(), spawn.most())));
            JsonObject one = new JsonObject();
            one.addProperty("type", spawn.type());
            one.addProperty("weight", spawn.weight());
            one.add("count", count);
            if (!kinds.has(spawn.category())) {
                kinds.add(spawn.category(), new JsonArray());
            }
            kinds.getAsJsonArray(spawn.category()).add(one);
        }
        JsonObject spawns = new JsonObject();
        spawns.add("spawn_costs", new JsonObject());
        spawns.add("spawns_by_category", kinds);
        JsonObject attribute = new JsonObject();
        attribute.add("argument", spawns);
        attribute.addProperty("modifier", "overlay");
        JsonObject attributes = new JsonObject();
        attributes.add("minecraft:gameplay/natural_mob_spawns", attribute);
        o.add("attributes", attributes);
        return o;
    }

    // --- making them ---

    /** The biomes of a square of quart cells, as the 26.x front ends answer it. */
    static void biomes(JsonObject request, JsonObject done) {
        BridgeWorld world = world(request);
        int size = request.get("size").getAsInt();
        Map<Object, Integer> places = new IdentityHashMap<>();
        for (Land land : possible(BridgeServer.number(world))) {
            places.put(land.biome(), places.size());
        }
        Object[] made = Lands.biomes(world, request.get("qx").getAsInt(), request.get("qz").getAsInt(), size);
        ByteBuffer out = ByteBuffer.allocate(size * size * 64 * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < size * size; i++) {
            int at = places.getOrDefault(made[i], 0);
            for (int y = 0; y < 64; y++) {
                out.putShort((short) at);
            }
        }
        done.addProperty("qy0", 0);
        done.addProperty("rows", 64);
        done.addProperty("data", Base64.getEncoder().encodeToString(out.array()));
    }

    /** A new chunk's terrain, section by section, as the 26.x front ends answer it. */
    static void chunk(JsonObject request, JsonObject done) {
        BridgeWorld world = world(request);
        String asked = Bridge.here;
        Bridge.here = world.name;
        try {
            int x = request.get("x").getAsInt();
            int z = request.get("z").getAsInt();
            Object generator = Generation.generator(world);
            made(generator).add(key(x, z));
            List<IntFunction<String>> made = Lands.chunk(generator, x, z);
            JsonArray sections = new JsonArray();
            for (int y = 0; y < made.size(); y++) {
                if (made.get(y) == null) {
                    continue;
                }
                Map<String, Integer> palette = new HashMap<>();
                JsonArray names = new JsonArray();
                ByteBuffer data = ByteBuffer.allocate(4096 * 2).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < 4096; i++) {
                    String state = made.get(y).apply(i);
                    Integer at = palette.get(state);
                    if (at == null) {
                        at = palette.size();
                        palette.put(state, at);
                        names.add(new com.google.gson.JsonPrimitive(state));
                    }
                    data.putShort((short) (int) at);
                }
                JsonObject one = new JsonObject();
                one.addProperty("y", y);
                one.add("palette", names);
                one.addProperty("data", Base64.getEncoder().encodeToString(data.array()));
                sections.add(one);
            }
            done.add("sections", sections);
        } finally {
            Bridge.here = asked;
        }
    }

    private static BridgeWorld world(JsonObject request) {
        BridgeWorld world = BridgeServer.world(request.get("dim").getAsString());
        world.getWorldInfo().randomSeed = request.get("seed").getAsLong();
        return world;
    }

    private static long key(int x, int z) {
        return (long) x << 32 | z & 0xFFFFFFFFL;
    }

    private static final Map<Object, Map<Long, ExtendedBlockStorage[]>> UNSEEN = new IdentityHashMap<>();

    /**
     * A section too far from the chunk being decorated for Horizon to show it, which this game would
     * have made on the spot: a mod's own land is made so here too; elsewhere it is flat stone. Never
     * just air: a mod looks for the ground below, and would look for ever.
     */
    static ExtendedBlockStorage unseen(BridgeWorld world, int x, int y, int z) {
        if (!own(BridgeServer.number(world))) {
            return y < 4 ? Lands.stone(y) : new ExtendedBlockStorage(y << 4, true);
        }
        Object generator = Generation.generator(world);
        Map<Long, ExtendedBlockStorage[]> near = UNSEEN.computeIfAbsent(generator, k -> new java.util.LinkedHashMap<Long, ExtendedBlockStorage[]>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, ExtendedBlockStorage[]> eldest) {
                return size() > 64;
            }
        });
        ExtendedBlockStorage[] made = near.get(key(x, z));
        if (made == null) {
            made(generator).add(key(x, z));
            near.put(key(x, z), made = Lands.terrain(generator, x, z));
        }
        return made[y] == null ? new ExtendedBlockStorage(y << 4, true) : made[y];
    }

    private static Set<Long> made(Object generator) {
        return MADE.computeIfAbsent(generator, k -> new HashSet<>());
    }

    /** What the generator puts on its terrain. Another process may have made that: this one's generator learns of it first. */
    static void populate(Object generator, int x, int z) {
        if (made(generator).add(key(x, z))) {
            Lands.chunk(generator, x, z);
        }
        Lands.populate(generator, x, z);
    }
}
