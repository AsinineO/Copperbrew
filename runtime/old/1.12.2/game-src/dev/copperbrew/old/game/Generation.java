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
 * <p>The mods' own dimensions are in {@link Dimensions}.
 * The mods' own biomes in the overworld decorate their chunks themselves, but for vanilla's ores, which Horizon places.
 */
final class Generation {
    /** The biome of the chunk being made, null at other times. */
    static Biome biome;
    /** Whether that is a mod's own biome in the overworld. */
    private static boolean wild;
    private static boolean listening;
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
        Dimensions.clear();
        DONE.clear();
    }

    static void export(Export export, JsonObject root) {
        JsonArray features = new JsonArray();
        JsonArray spawns = new JsonArray();
        Map<Biome, Map<Biome.SpawnListEntry, Boolean>> own = new IdentityHashMap<>();
        for (String[] one : Biomes.WAS) {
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
        root.add("java_dimensions", Dimensions.export(export, features));
        root.add("wild_biomes", Dimensions.overworld(export, features));
        root.add("code_features", features);
        root.add("code_spawns", spawns);
    }

    static void feature(JsonObject request, JsonObject done) throws Exception {
        long started = System.nanoTime();
        String was = request.get("feature").getAsString();
        was = was.substring(was.indexOf('/') + 1);
        boolean own = was.equals(Dimensions.FEATURE);
        if (own && request.get("dim").isJsonNull()) {
            done.addProperty("placed", false); // the biome was put in a dimension of Horizon's
            return;
        }
        BridgeWorld world = own ? BridgeServer.world(request.get("dim").getAsString()) : BridgeServer.world(was.equals("hell") ? -1 : was.equals("sky") ? 1 : 0);
        BlockPos at = Ops.pos(request.getAsJsonArray("at"));
        int x = at.getX() >> 4;
        int z = at.getZ() >> 4;
        if (DONE.put(world.name + " " + x + " " + z, true) != null) {
            done.addProperty("placed", false);
            return;
        }
        world.getWorldInfo().randomSeed = request.get("world_seed").getAsLong();
        wild = was.startsWith(Dimensions.WILD);
        biome = own ? null : wild ? (Biome) Dimensions.wild(was.substring(Dimensions.WILD.length())) : Biome.REGISTRY.getObject(new ResourceLocation(was));
        writes = new JsonArray();
        String asked = Bridge.here;
        Bridge.here = world.name; // Horizon is asked by the chunk it is making, whatever dimension that is
        world.forget(x, z); // a tick waiting for this very chunk may have noted its neighbours as not there
        try {
            IChunkGenerator generator = generator(world);
            Random random = new Random(request.get("seed").getAsLong());
            attempt(() -> {
                if (own) {
                    Dimensions.populate(generator, x, z);
                } else {
                    populate(world, generator, random, x, z);
                }
            });
            attempt(() -> GameRegistry.generateWorld(x, z, world, generator, world.getChunkProvider()));
            done.addProperty("placed", writes.size() > 0);
            done.add("writes", writes);
            done.addProperty("java_us", (System.nanoTime() - started) / 1000);
        } finally {
            writes = null;
            biome = null;
            wild = false;
            Bridge.here = asked;
            world.forget(x, z); // read while it was being made
        }
    }

    static IChunkGenerator generator(BridgeWorld world) {
        return GENERATORS.computeIfAbsent(world.provider.getDimension(), k -> world.provider.createChunkGenerator());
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
        if (wild) {
            if (!listening) {
                listening = true;
                MinecraftForge.ORE_GEN_BUS.register(new NoOres());
            }
            try {
                biome.decorate(world, random, new BlockPos(x * 16, 0, z * 16));
            } finally {
                biome.decorator.decorating = false; // left set when a mod's part failed
            }
            MinecraftForge.EVENT_BUS.post(new PopulateChunkEvent.Post(generator, world, random, x, z, false));
            return;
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
        JsonArray one = Ops.array(pos);
        one.add(new JsonPrimitive(Names.of(state)));
        writes.add(one);
    }

    /** Horizon has placed vanilla's ores where a mod's biome decorates itself. */
    public static final class NoOres {
        @net.minecraftforge.fml.common.eventhandler.SubscribeEvent(priority = net.minecraftforge.fml.common.eventhandler.EventPriority.LOWEST)
        public void ore(OreGenEvent.GenerateMinable event) {
            if (wild && event.getType() != OreGenEvent.GenerateMinable.EventType.CUSTOM) {
                event.setResult(net.minecraftforge.fml.common.eventhandler.Event.Result.DENY);
            }
        }
    }
}
