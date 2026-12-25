package dev.copperbrew.old.game;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.EnumCreatureType;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.util.Vec3;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.common.DimensionManager;

/** What {@link Dimensions} asks of this version's classes. */
final class Lands {
    private Lands() {
    }

    static Integer[] all() {
        return DimensionManager.getStaticDimensionIDs();
    }

    static String kind(int dimension) {
        return DimensionManager.createProviderFor(dimension).getDimensionName();
    }

    static boolean several(int dimension) {
        int type = DimensionManager.getProviderType(dimension);
        return java.util.Arrays.stream(all()).filter(other -> DimensionManager.getProviderType(other) == type).count() > 1;
    }

    static String mod(int dimension) {
        return mod(DimensionManager.createProviderFor(dimension).getClass());
    }

    private static String mod(Class<?> code) {
        for (ModContainer mod : Loader.instance().getActiveModList()) {
            if (code.getPackage() != null && mod.getOwnedPackages().contains(code.getPackage().getName()) && !mod.getModId().equals("minecraft")) {
                return Sprites.safe(mod.getModId());
            }
        }
        return "copperbrew_bridge";
    }

    /** This game's biomes have a number and a name to show, and no mod's id. */
    static List<Dimensions.Land> biomes() {
        List<Dimensions.Land> all = new ArrayList<>();
        java.util.Set<String> taken = new java.util.HashSet<>();
        for (BiomeGenBase biome : BiomeGenBase.getBiomeGenArray()) {
            if (biome == null) {
                continue;
            }
            boolean vanilla = biome.getClass().getName().startsWith("net.minecraft.");
            List<Dimensions.Spawn> spawns = new ArrayList<>();
            for (EnumCreatureType type : EnumCreatureType.values()) {
                for (Object listed : biome.getSpawnableList(type)) {
                    BiomeGenBase.SpawnListEntry spawn = (BiomeGenBase.SpawnListEntry) listed;
                    String kind = (String) EntityList.classToStringMapping.get(spawn.entityClass);
                    if (kind != null && spawn.itemWeight > 0 && !spawn.entityClass.getName().startsWith("net.minecraft.")) { // shortcut: vanilla's are left out, until Names has their names of 26.3
                        spawns.add(new Dimensions.Spawn(type == EnumCreatureType.monster ? "monster" : type == EnumCreatureType.creature ? "creature"
                                : type == EnumCreatureType.ambient ? "ambient" : "water_creature", Creatures.id(kind), spawn.itemWeight, spawn.minGroupCount, spawn.maxGroupCount));
                    }
                }
            }
            String name = Sprites.safe(String.valueOf(biome.biomeName).replace(' ', '_'));
            name = taken.add(name) ? name : name + "_" + biome.biomeID;
            all.add(new Dimensions.Land(biome, vanilla, vanilla ? "minecraft" : mod(biome.getClass()), name, biome.temperature, biome.rainfall,
                    biome.canSpawnLightningBolt() || biome.getEnableSnow(), biome.getWaterColorMultiplier(),
                    vanilla ? null : Dimensions.attempt("the grass of " + name, () -> biome.getBiomeGrassColor(0, 64, 0)),
                    vanilla ? null : Dimensions.attempt("the leaves of " + name, () -> biome.getBiomeFoliageColor(0, 64, 0)), spawns));
        }
        return all;
    }

    static Dimensions.Sky sky(BridgeWorld world) {
        WorldProvider p = world.provider;
        return new Dimensions.Sky(!p.hasNoSky, p.isHellWorld, p.getMovementFactor(), p.lightBrightnessTable[0], p.getActualHeight(), p.getCloudHeight(),
                p.isHellWorld, p.canRespawnHere(), Dimensions.attempt("the fog of " + world.name, () -> color(p.getFogColor(0, 0))),
                Dimensions.attempt("the sky of " + world.name, () -> color(p.getSkyColor(new EntityItem(world), 0))));
    }

    private static int color(Vec3 c) {
        return (int) (c.xCoord * 255) << 16 | (int) (c.yCoord * 255) << 8 | (int) (c.zCoord * 255);
    }

    static Object[] biomes(BridgeWorld world, int qx, int qz, int size) {
        return world.provider.worldChunkMgr.getBiomesForGeneration(null, qx, qz, size, size);
    }

    /** The new chunk's sections from the bottom up, each its blocks' names (x fastest, then z, then y), null where it is empty. */
    static List<IntFunction<String>> chunk(Object generator, int x, int z) {
        List<IntFunction<String>> all = new ArrayList<>();
        for (ExtendedBlockStorage section : terrain(generator, x, z)) {
            all.add(section == null || section.isEmpty() ? null
                    : i -> Names.of(State.of(section.getBlockByExtId(i & 15, i >> 8, i >> 4 & 15), section.getExtBlockMetadata(i & 15, i >> 8, i >> 4 & 15))));
        }
        return all;
    }

    static ExtendedBlockStorage[] terrain(Object generator, int x, int z) {
        return ((IChunkProvider) generator).provideChunk(x, z).getBlockStorageArray();
    }

    /** Each world type's layout of the overworld: the biomes of the square of 32 by 32 quart cells at a place. */
    static void layouts(BridgeWorld world, java.util.function.Consumer<java.util.function.BiFunction<Integer, Integer, Object[]>> each) {
        net.minecraft.world.WorldType was = world.getWorldInfo().getTerrainType();
        try {
            for (net.minecraft.world.WorldType type : net.minecraft.world.WorldType.worldTypes) {
                if (type == null || type != net.minecraft.world.WorldType.DEFAULT && type.getClass().getName().startsWith("net.minecraft.")) {
                    continue;
                }
                try {
                    world.getWorldInfo().setTerrainType(type);
                    net.minecraft.world.biome.WorldChunkManager manager = type.getChunkManager(world);
                    each.accept((x, z) -> manager.getBiomesForGeneration(null, x, z, 32, 32));
                } catch (RuntimeException | LinkageError e) {
                    Bridge.once("the layout of " + type.getWorldTypeName(), e);
                }
            }
        } finally {
            world.getWorldInfo().setTerrainType(was);
        }
    }

    static float height(Object biome) {
        return ((BiomeGenBase) biome).minHeight;
    }

    /** What a biome's ground is of: its top, or what is below that. */
    static String ground(Object biome, boolean top) {
        BiomeGenBase b = (BiomeGenBase) biome;
        String name = Names.of(State.of(top ? b.topBlock : b.fillerBlock, top ? b.topBlockMetadata : 0));
        return name != null ? name : top ? "minecraft:grass_block" : "minecraft:dirt";
    }

    static ExtendedBlockStorage stone(int y) {
        ExtendedBlockStorage section = new ExtendedBlockStorage(y << 4, true);
        for (int i = 0; i < 4096; i++) {
            section.setExtBlockID(i & 15, i >> 8, i >> 4 & 15, net.minecraft.init.Blocks.stone);
        }
        return section;
    }

    static void populate(Object generator, int x, int z) {
        ((IChunkProvider) generator).populate((IChunkProvider) generator, x, z);
    }
}
