package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.data.BuiltinRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraftforge.common.world.BiomeGenerationSettingsBuilder;
import net.minecraftforge.common.world.MobSpawnInfoBuilder;
import net.minecraftforge.event.world.BiomeLoadingEvent;

/**
 * What the mods' code adds to Minecraft's biomes (ores, trees, creatures): before 1.19 no data file says it, a
 * mod is asked while each biome loads. Each biome of 26.3 is shown to the mods as the biome it was, and what
 * they add is told as features the bridge places by the mods' own code, and as spawns.
 *
 * <p>shortcut: what a mod takes out of a biome stays in, and structures it adds are left out.
 */
final class OldBiomes {
    /** Biomes of 26.3 and what each was in 1.16.5, where that is another name; caves had no biomes of their own. */
    private static final String WAS = "cherry_grove flower_forest dappled_forest forest frozen_peaks snowy_mountains "
            + "jagged_peaks snowy_mountains grove snowy_taiga snowy_slopes snowy_tundra mangrove_swamp swamp meadow plains "
            + "old_growth_birch_forest tall_birch_forest old_growth_pine_taiga giant_tree_taiga "
            + "old_growth_spruce_taiga giant_spruce_taiga pale_garden dark_forest snowy_plains snowy_tundra "
            + "sparse_jungle jungle_edge stony_peaks mountains stony_shore stone_shore windswept_forest wooded_mountains "
            + "windswept_gravelly_hills gravelly_mountains windswept_hills mountains windswept_savanna shattered_savanna "
            + "wooded_badlands wooded_badlands_plateau";
    private static final String SAME = "badlands bamboo_jungle basalt_deltas beach birch_forest cold_ocean crimson_forest "
            + "dark_forest deep_cold_ocean deep_frozen_ocean deep_lukewarm_ocean deep_ocean desert end_barrens end_highlands "
            + "end_midlands eroded_badlands flower_forest forest frozen_ocean frozen_river ice_spikes jungle lukewarm_ocean "
            + "mushroom_fields nether_wastes ocean plains river savanna savanna_plateau small_end_islands snowy_beach "
            + "snowy_taiga soul_sand_valley sunflower_plains swamp taiga the_end warm_ocean warped_forest";

    /** The features of each id told, as `namespace:code/<biome>/<step>`. */
    private static Map<String, List<ConfiguredFeature<?, ?>>> added;
    private static final JsonArray FEATURES = new JsonArray();
    private static final JsonArray SPAWNS = new JsonArray();
    /** The features placed in the latest chunks: two biomes of a chunk may both name one. */
    private static final Map<String, Set<ConfiguredFeature<?, ?>>> DONE = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Set<ConfiguredFeature<?, ?>>> eldest) {
            return size() > 256;
        }
    };

    private OldBiomes() {
    }

    static void export(JsonObject root) {
        try {
            ask();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        root.add("code_features", FEATURES);
        root.add("code_spawns", SPAWNS);
    }

    private static synchronized void ask() throws ReflectiveOperationException {
        if (added != null) {
            return;
        }
        added = new HashMap<>();
        Map<String, List<String>> now = new LinkedHashMap<>();
        for (String same : SAME.split(" ")) {
            now.computeIfAbsent(same, k -> new ArrayList<>()).add("minecraft:" + same);
        }
        String[] was = WAS.split(" ");
        for (int i = 0; i < was.length; i += 2) {
            now.computeIfAbsent(was[i + 1], k -> new ArrayList<>()).add("minecraft:" + was[i]);
        }
        String owner = net.minecraftforge.fml.ModList.get().getMods().stream().map(m -> m.getModId())
                .filter(id -> !id.equals("minecraft") && !id.equals("forge") && !id.startsWith("copperbrew")).sorted().findFirst().orElse(null);
        if (owner == null) {
            return;
        }
        var climate = Names.declaredField(Biome.class, "climateSettings");
        climate.setAccessible(true);
        for (var entry : now.entrySet()) {
            Biome biome = BuiltinRegistries.BIOME.get(new ResourceLocation(entry.getKey()));
            var made = new BiomeGenerationSettingsBuilder(biome.getGenerationSettings());
            var lives = new MobSpawnInfoBuilder(biome.getMobSettings());
            Set<Object> before = Collections.newSetFromMap(new IdentityHashMap<>());
            for (var step : GenerationStep.Decoration.values()) {
                before.addAll(made.getFeatures(step));
            }
            for (MobCategory kind : MobCategory.values()) {
                before.addAll(biome.getMobSettings().getMobs(kind));
            }
            net.minecraftforge.common.MinecraftForge.EVENT_BUS.post(new BiomeLoadingEvent(new ResourceLocation(entry.getKey()),
                    (Biome.ClimateSettings) climate.get(biome), biome.getBiomeCategory(), biome.getDepth(), biome.getScale(),
                    biome.getSpecialEffects(), made, lives));
            JsonArray biomes = new JsonArray();
            entry.getValue().forEach(biomes::add);
            for (var step : GenerationStep.Decoration.values()) {
                List<ConfiguredFeature<?, ?>> features = new ArrayList<>();
                for (var feature : made.getFeatures(step)) {
                    if (!before.contains(feature)) {
                        features.add(feature.get());
                    }
                }
                if (!features.isEmpty()) {
                    JsonObject told = new JsonObject();
                    String id = owner + ":code/" + entry.getKey() + "/" + step.name().toLowerCase(java.util.Locale.ROOT);
                    added.put(id, features);
                    told.addProperty("id", id);
                    told.addProperty("step", step.name().toLowerCase(java.util.Locale.ROOT));
                    told.add("biomes", biomes);
                    FEATURES.add(told);
                }
            }
            for (MobCategory kind : MobCategory.values()) {
                for (var spawn : lives.getSpawner(kind)) {
                    if (!before.contains(spawn)) {
                        JsonObject told = new JsonObject();
                        told.addProperty("type", net.minecraft.core.Registry.ENTITY_TYPE.getKey(spawn.type).toString());
                        told.addProperty("weight", weight(spawn));
                        told.addProperty("minCount", spawn.minCount);
                        told.addProperty("maxCount", spawn.maxCount);
                        told.add("biomes", biomes);
                        SPAWNS.add(told);
                    }
                }
            }
        }
    }

    private static int weight(net.minecraft.util.WeighedRandom.WeighedRandomItem spawn) throws ReflectiveOperationException {
        var weight = Names.declaredField(net.minecraft.util.WeighedRandom.WeighedRandomItem.class, "weight");
        weight.setAccessible(true);
        return weight.getInt(spawn);
    }

    /** Places the features `id` stands for in the chunk at `at`; null where it is no such id. */
    static Boolean place(String id, WorldGenRegion region, ChunkGenerator generator, Random random, BlockPos at, String dimension)
            throws ReflectiveOperationException {
        if (!id.contains(":code/")) {
            return null;
        }
        ask();
        var done = DONE.computeIfAbsent(dimension + at.toShortString() + BridgeLevel.seed, k -> Collections.newSetFromMap(new IdentityHashMap<>()));
        boolean placed = false;
        for (var feature : added.getOrDefault(id, List.of())) {
            if (done.add(feature)) {
                try {
                    placed |= feature.place(region, generator, random, at);
                } catch (RuntimeException | LinkageError e) {
                    System.err.println("Copperbrew: a feature of " + id + " failed: " + e);
                }
            }
        }
        return placed;
    }
}
