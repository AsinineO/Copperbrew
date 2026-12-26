package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.MobSpawnSettings;

/**
 * What the mods' code changes in biomes (ores, plants, creatures): Fabric's {@code BiomeModifications}, and kinds of
 * NeoForge's biome modifiers of the mods' own. No file says it in a form Horizon reads, so the loader makes the
 * changes here, and the export tells how each biome came out different.
 */
final class BridgeBiomes {
    private static final String FABRIC = "net.fabricmc.fabric.impl.biome.modification.BiomeModificationImpl";
    private static final List<String> FORGES = List.of("net.neoforged.neoforge.", "net.minecraftforge.");
    private static boolean applied;

    private BridgeBiomes() {
    }

    /** The biomes as the mods left them: a feature placed by the mods' code asks whether its biome has it. */
    static synchronized void apply() {
        if (applied) {
            return;
        }
        applied = true;
        RegistryAccess registries = HorizonExport.registries();
        try {
            fabric(registries);
            var modifiers = modifiers(registries, true);
            if (!modifiers.isEmpty()) {
                BridgeServer.withStandIn(() -> {
                    for (Holder<Biome> biome : biomes(registries).values()) {
                        Object info = Biome.class.getMethod("modifiableBiomeInfo").invoke(biome.value());
                        Method all = named(info.getClass(), "applyBiomeModifiers");
                        all.invoke(info, Arrays.copyOf(new Object[] {biome, modifiers, registries}, all.getParameterCount()));
                    }
                });
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the mods' changes to biomes were not made: " + cause(e));
        }
    }

    /** {@code [{"add": true, "step": 6, "features": [...], "biomes": [...] or "#tag"}]}, and the same with "carvers" or "spawners". */
    static JsonArray describe(List<String> warnings) {
        RegistryAccess registries = HorizonExport.registries();
        Map<String, Holder<Biome>> biomes = biomes(registries);
        Changes changes = new Changes(registries);
        try {
            BridgeServer.withStandIn(() -> {
                for (Object modifier : modifiers(registries, false)) {
                    for (var biome : biomes.entrySet()) {
                        try {
                            modified(modifier, biome.getKey(), biome.getValue(), changes);
                        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                            warnings.add("a mod's changes to biomes are left out: " + modifier.getClass().getName() + ": " + cause(e));
                            break;
                        }
                    }
                }
            });
            Map<String, JsonObject> before = new LinkedHashMap<>();
            biomes.forEach((id, biome) -> before.put(id, changes.whole(biome.value())));
            fabric(registries);
            biomes.forEach((id, biome) -> changes.between(id, before.get(id), changes.whole(biome.value())));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            warnings.add("the mods' changes to biomes were not made: " + cause(e));
        }
        return changes.grouped(registries, biomes);
    }

    private static Throwable cause(Throwable e) {
        while (e.getCause() != null) {
            e = e.getCause();
        }
        return e;
    }

    private static Map<String, Holder<Biome>> biomes(RegistryAccess registries) {
        Map<String, Holder<Biome>> out = new TreeMap<>();
        registries.lookupOrThrow(Registries.BIOME).listElements().forEach(b -> out.put(b.key().identifier().toString(), b));
        return out;
    }

    private static Method named(Class<?> kind, String name) {
        return Arrays.stream(kind.getMethods()).filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
    }

    /** Fabric API's own turn over the biomes, as when a server starts. */
    private static void fabric(RegistryAccess registries) throws ReflectiveOperationException {
        Class<?> all;
        try {
            all = Class.forName(FABRIC);
            all.getMethod("finalizeWorldGen", RegistryAccess.class);
        } catch (ReflectiveOperationException e) {
            return; // no Fabric, or as a NeoForge mod: a modifier like the others
        }
        all.getMethod("finalizeWorldGen", RegistryAccess.class).invoke(all.getField("INSTANCE").get(null), HorizonExport.withDimensions());
    }

    /** NeoForge's biome modifiers; without its own kinds, which Horizon reads from the mods' files. */
    @SuppressWarnings("unchecked")
    private static List<Object> modifiers(RegistryAccess registries, boolean all) throws ReflectiveOperationException {
        List<Object> out = new ArrayList<>();
        for (String forge : FORGES) {
            Class<?> keys;
            try {
                keys = Class.forName(forge + "registries." + (forge.contains("neoforged") ? "NeoForgeRegistries$Keys" : "ForgeRegistries$Keys"));
            } catch (ClassNotFoundException e) {
                continue;
            }
            var found = registries.lookup((ResourceKey<Registry<Object>>) keys.getField("BIOME_MODIFIERS").get(null)).orElse(null);
            if (found != null) {
                for (Object modifier : found.listElements().map(m -> m.value()).toList()) {
                    if (all || !modifier.getClass().getName().startsWith(forge)) {
                        out.add(modifier);
                    }
                }
            }
        }
        return out;
    }

    /** What one modifier makes of one biome, on a copy. */
    private static void modified(Object modifier, String id, Holder<Biome> biome, Changes changes) throws ReflectiveOperationException {
        Object info = Biome.class.getMethod("modifiableBiomeInfo").invoke(biome.value());
        Object was = info.getClass().getMethod("getOriginalBiomeInfo").invoke(info);
        Class<?> builder = Class.forName(was.getClass().getName() + "$Builder", false, was.getClass().getClassLoader());
        Object made = builder.getMethod("copyOf", was.getClass()).invoke(null, was);
        Class<?> kind = Arrays.stream(FORGES.toArray(new String[0])).filter(f -> was.getClass().getName().startsWith(f)).map(f -> {
            try {
                return Class.forName(f + "common.world.BiomeModifier");
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }).findFirst().orElseThrow();
        Method modify = named(kind, "modify");
        for (Object phase : modify.getParameterTypes()[1].getEnumConstants()) {
            modify.invoke(modifier, biome, phase, made);
        }
        Object now = builder.getMethod("build").invoke(made);
        changes.between(id, changes.told(was), changes.told(now));
    }

    private static final class Changes {
        private final com.mojang.serialization.DynamicOps<JsonElement> ops;
        /** What changed (kind, step, what, added or not) and in which biomes, as first met: the mods' order. */
        private final Map<String, List<String>> all = new LinkedHashMap<>();
        private final Map<String, JsonObject> what = new LinkedHashMap<>();

        Changes(RegistryAccess registries) {
            ops = registries.createSerializationContext(JsonOps.INSTANCE);
        }

        JsonObject whole(Biome biome) {
            return written(Biome.DIRECT_CODEC, biome);
        }

        /** The parts of the loader's record of a biome that hold features, carvers and spawns, as one object. */
        JsonObject told(Object info) throws ReflectiveOperationException {
            JsonObject out = new JsonObject();
            for (var part : info.getClass().getRecordComponents()) {
                Object value = part.getAccessor().invoke(info);
                JsonObject told = new JsonObject();
                if (value instanceof BiomeGenerationSettings land) {
                    told = written(BiomeGenerationSettings.CODEC.codec(), land);
                } else if (value instanceof MobSpawnSettings lives) {
                    told = written(MobSpawnSettings.CODEC, lives);
                } else if (value instanceof net.minecraft.world.attribute.EnvironmentAttributeMap rules) {
                    told.add("attributes", written(net.minecraft.world.attribute.EnvironmentAttributeMap.CODEC, rules));
                }
                told.entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
            }
            return out;
        }

        private <T> JsonObject written(com.mojang.serialization.Codec<T> codec, T value) {
            return codec.encodeStart(ops, value).result().map(JsonElement::getAsJsonObject).orElseGet(JsonObject::new);
        }

        void between(String biome, JsonObject was, JsonObject now) {
            List<JsonElement> before = steps(was);
            List<JsonElement> after = steps(now);
            for (int step = 0; step < Math.max(before.size(), after.size()); step++) {
                differ(biome, "features", step, step < before.size() ? before.get(step) : new JsonArray(), step < after.size() ? after.get(step) : new JsonArray());
            }
            differ(biome, "carvers", 0, listed(was, "carvers"), listed(now, "carvers"));
            differ(biome, "spawners", 0, spawners(was), spawners(now));
        }

        private static List<JsonElement> steps(JsonObject told) {
            List<JsonElement> out = new ArrayList<>();
            if (told.get("features") instanceof JsonArray steps) {
                steps.forEach(out::add);
            }
            return out;
        }

        /** Carvers were by step once; one alone may be told without its list. */
        private static JsonArray listed(JsonObject told, String key) {
            JsonArray out = new JsonArray();
            if (told.get(key) instanceof JsonObject byStep) {
                byStep.entrySet().forEach(e -> flat(e.getValue(), out));
            } else {
                flat(told.get(key), out);
            }
            return out;
        }

        private static void flat(JsonElement value, JsonArray out) {
            if (value instanceof JsonArray several) {
                out.addAll(several);
            } else if (value != null) {
                out.add(value);
            }
        }

        private static JsonArray spawners(JsonObject told) {
            JsonElement at = told; // a biome's attribute since 26.3
            for (String key : List.of("attributes", "minecraft:gameplay/natural_mob_spawns", "argument")) {
                at = at instanceof JsonObject inside ? inside.get(key) : null;
            }
            return at instanceof JsonObject spawns ? listed(spawns, "spawns_by_category")
                    : listed(told, told.has("spawners") ? "spawners" : "spawns_by_category");
        }

        private void differ(String biome, String kind, int step, JsonElement was, JsonElement now) {
            JsonArray before = new JsonArray();
            JsonArray after = new JsonArray();
            flat(was, before);
            flat(now, after);
            for (JsonElement one : after) {
                if (!before.contains(one)) {
                    note(biome, kind, step, one, true);
                }
            }
            for (JsonElement one : before) {
                if (!after.contains(one)) {
                    note(biome, kind, step, one, false);
                }
            }
        }

        private void note(String biome, String kind, int step, JsonElement one, boolean add) {
            if (!kind.equals("spawners") && !one.isJsonPrimitive()) {
                return; // written out in the biome itself, not a file Horizon can name
            }
            JsonObject told = new JsonObject();
            told.addProperty("add", add);
            told.addProperty("kind", kind);
            told.addProperty("step", step);
            told.add("what", one);
            what.putIfAbsent(told.toString(), told);
            List<String> biomes = all.computeIfAbsent(told.toString(), k -> new ArrayList<>());
            if (!biomes.contains(biome)) {
                biomes.add(biome);
            }
        }

        JsonArray grouped(RegistryAccess registries, Map<String, Holder<Biome>> biomes) {
            Map<String, List<String>> worlds = new LinkedHashMap<>();
            for (String world : List.of("is_overworld", "is_nether", "is_end")) {
                List<String> in = new ArrayList<>();
                biomes.forEach((id, biome) -> {
                    if (biome.tags().anyMatch(t -> t.location().toString().equals("minecraft:" + world))) {
                        in.add(id);
                    }
                });
                worlds.put(world, in);
            }
            JsonArray out = new JsonArray();
            all.forEach((key, those) -> {
                JsonObject told = what.get(key);
                // In all of Minecraft's own biomes of a dimension: so in the mods' too, which another engine may have.
                String whole = worlds.entrySet().stream().filter(w -> w.getValue().containsAll(those)
                        && those.containsAll(w.getValue().stream().filter(b -> b.startsWith("minecraft:")).toList()))
                        .filter(w -> !w.getValue().isEmpty()).map(Map.Entry::getKey).findFirst().orElse(null);
                if (whole != null) {
                    told.addProperty("biomes", "#minecraft:" + whole);
                } else {
                    JsonArray in = new JsonArray();
                    those.forEach(in::add);
                    told.add("biomes", in);
                }
                out.add(told);
            });
            return out;
        }
    }
}
