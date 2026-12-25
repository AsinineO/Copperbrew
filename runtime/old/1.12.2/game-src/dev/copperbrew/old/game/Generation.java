package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.EnumCreatureType;
import net.minecraft.init.Blocks;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.gen.IChunkGenerator;
import net.minecraft.world.gen.feature.WorldGenMinable;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.terraingen.DecorateBiomeEvent;
import net.minecraftforge.event.terraingen.OreGenEvent;
import net.minecraftforge.event.terraingen.PopulateChunkEvent;
import net.minecraftforge.event.terraingen.TerrainGen;
import net.minecraftforge.fml.common.registry.GameRegistry;

/**
 * What the mods' code adds to a new chunk. This game has no data for it: a mod's generators are called for
 * each chunk, so each biome gets one feature that calls them all, once for a chunk.
 *
 * <p>shortcut: the mods' own biomes and dimensions are left out, until an old game's terrain is asked for too.
 */
final class Generation {
    /** What each biome of 26.3 was here. */
    private static final String[][] WAS = {
        {"plains", "plains", "meadow"}, {"desert", "desert"}, {"extreme_hills", "windswept_hills", "windswept_gravelly_hills", "stony_peaks"},
        {"extreme_hills_with_trees", "windswept_forest"}, {"forest", "forest", "dappled_forest"}, {"mutated_forest", "flower_forest", "cherry_grove"},
        {"taiga", "taiga"}, {"swampland", "swamp", "mangrove_swamp"}, {"river", "river"}, {"hell", "nether_wastes", "crimson_forest", "warped_forest", "soul_sand_valley", "basalt_deltas"},
        {"sky", "the_end", "end_highlands", "end_midlands", "end_barrens", "small_end_islands"}, {"frozen_ocean", "frozen_ocean", "deep_frozen_ocean"},
        {"frozen_river", "frozen_river"}, {"ice_flats", "snowy_plains", "snowy_slopes"}, {"ice_mountains", "frozen_peaks", "jagged_peaks"},
        {"mutated_ice_flats", "ice_spikes"}, {"mushroom_island", "mushroom_fields"}, {"beaches", "beach"}, {"jungle", "jungle", "bamboo_jungle"},
        {"jungle_edge", "sparse_jungle"}, {"ocean", "ocean", "cold_ocean", "lukewarm_ocean", "warm_ocean"}, {"deep_ocean", "deep_ocean", "deep_cold_ocean", "deep_lukewarm_ocean"},
        {"stone_beach", "stony_shore"}, {"cold_beach", "snowy_beach"}, {"birch_forest", "birch_forest"}, {"mutated_birch_forest", "old_growth_birch_forest"},
        {"roofed_forest", "dark_forest", "pale_garden"}, {"taiga_cold", "snowy_taiga", "grove"}, {"redwood_taiga", "old_growth_pine_taiga"},
        {"mutated_redwood_taiga", "old_growth_spruce_taiga"}, {"savanna", "savanna"}, {"savanna_rock", "savanna_plateau"}, {"mutated_savanna", "windswept_savanna"},
        {"mutated_plains", "sunflower_plains"}, {"mesa", "badlands"}, {"mutated_mesa", "eroded_badlands"}, {"mesa_rock", "wooded_badlands"}};

    /** The biome of the chunk being made, null at other times. */
    static Biome biome;
    /** What has been put in it, for the answer: Horizon writes it all at once. */
    static JsonArray writes;
    private static final Map<Integer, IChunkGenerator> GENERATORS = new HashMap<>();
    /** The latest chunks done: a chunk on two biomes is asked for twice. */
    private static final Map<String, Boolean> DONE = new LinkedHashMap<String, Boolean>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 512;
        }
    };

    private Generation() {
    }

    static void clear() {
        GENERATORS.clear();
        DONE.clear();
    }

    static void export(JsonObject root) {
        JsonArray features = new JsonArray();
        JsonArray spawns = new JsonArray();
        Map<Biome, Map<Biome.SpawnListEntry, Boolean>> own = new IdentityHashMap<>();
        for (String[] one : WAS) {
            Biome biome = Biome.REGISTRY.getObject(new ResourceLocation(one[0]));
            JsonArray biomes = new JsonArray();
            for (int i = 1; i < one.length; i++) {
                biomes.add("minecraft:" + one[i]);
            }
            JsonObject feature = new JsonObject();
            feature.addProperty("id", Export.namespace() + ":code/" + one[0]);
            feature.addProperty("step", "top_layer_modification");
            feature.add("biomes", biomes);
            features.add(feature);
            for (EnumCreatureType type : EnumCreatureType.values()) {
                for (Biome.SpawnListEntry spawn : biome.getSpawnableList(type)) {
                    ResourceLocation id = EntityList.getKey(spawn.entityClass);
                    if (id != null && !Names.vanilla(id)) {
                        JsonObject o = new JsonObject();
                        o.addProperty("type", id.toString());
                        o.addProperty("weight", spawn.itemWeight);
                        o.addProperty("minCount", spawn.minGroupCount);
                        o.addProperty("maxCount", spawn.maxGroupCount);
                        o.add("biomes", biomes);
                        spawns.add(o);
                    }
                }
            }
        }
        root.add("code_features", features);
        root.add("code_spawns", spawns);
    }

    static void feature(JsonObject request, JsonObject done) throws Exception {
        long started = System.nanoTime();
        String was = request.get("feature").getAsString();
        was = was.substring(was.indexOf('/') + 1);
        BridgeWorld world = BridgeServer.world(was.equals("hell") ? -1 : was.equals("sky") ? 1 : 0);
        BlockPos at = Bridge.pos(request.getAsJsonArray("at"));
        int x = at.getX() >> 4;
        int z = at.getZ() >> 4;
        if (DONE.put(world.name + " " + x + " " + z, true) != null) {
            done.addProperty("placed", false);
            return;
        }
        world.getWorldInfo().randomSeed = request.get("world_seed").getAsLong();
        biome = Biome.REGISTRY.getObject(new ResourceLocation(was));
        writes = new JsonArray();
        String asked = Bridge.here;
        Bridge.here = world.name; // Horizon is asked by the chunk it is making, whatever dimension that is
        try {
            IChunkGenerator generator = GENERATORS.computeIfAbsent(world.provider.getDimension(), k -> world.provider.createChunkGenerator());
            Random random = new Random(request.get("seed").getAsLong());
            attempt(() -> populate(world, generator, random, x, z));
            attempt(() -> GameRegistry.generateWorld(x, z, world, generator, world.getChunkProvider()));
            done.addProperty("placed", writes.size() > 0);
            done.add("writes", writes);
            done.addProperty("java_us", (System.nanoTime() - started) / 1000);
        } finally {
            writes = null;
            biome = null;
            Bridge.here = asked;
            world.forget(x, z); // read while it was being made
        }
    }

    private static void attempt(Runnable make) {
        try {
            make.run();
        } catch (RuntimeException | LinkageError e) {
            Bridge.once("making a chunk", e);
        }
    }

    /** Minecraft's own steps, as events only: what they make, Horizon has made. */
    private static void populate(BridgeWorld world, IChunkGenerator generator, Random random, int x, int z) {
        BlockPos corner = new BlockPos(x * 16, 0, z * 16);
        ChunkPos chunk = new ChunkPos(x, z);
        MinecraftForge.EVENT_BUS.post(new PopulateChunkEvent.Pre(generator, world, random, x, z, false));
        for (PopulateChunkEvent.Populate.EventType type : PopulateChunkEvent.Populate.EventType.values()) {
            TerrainGen.populate(generator, world, random, x, z, false, type);
        }
        MinecraftForge.EVENT_BUS.post(new DecorateBiomeEvent.Pre(world, random, chunk));
        MinecraftForge.ORE_GEN_BUS.post(new OreGenEvent.Pre(world, random, corner));
        WorldGenMinable nothing = new WorldGenMinable(Blocks.STONE.getDefaultState(), 1);
        for (OreGenEvent.GenerateMinable.EventType type : OreGenEvent.GenerateMinable.EventType.values()) {
            TerrainGen.generateOre(world, random, nothing, corner, type);
        }
        MinecraftForge.ORE_GEN_BUS.post(new OreGenEvent.Post(world, random, corner));
        for (DecorateBiomeEvent.Decorate.EventType type : DecorateBiomeEvent.Decorate.EventType.values()) {
            TerrainGen.decorate(world, random, chunk, type);
        }
        MinecraftForge.EVENT_BUS.post(new DecorateBiomeEvent.Post(world, random, chunk));
        MinecraftForge.EVENT_BUS.post(new PopulateChunkEvent.Post(generator, world, random, x, z, false));
    }

    static void write(BlockPos pos, IBlockState state) {
        JsonArray one = Bridge.array(pos);
        one.add(new JsonPrimitive(Names.of(state)));
        writes.add(one);
    }
}
