package dev.copperbrew.old.game;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.EnumCreatureType;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraft.world.gen.IChunkGenerator;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.ModContainer;

/** What {@link Dimensions} asks of this version's classes. */
final class Lands {
    private Lands() {
    }

    static Integer[] all() {
        return DimensionManager.getStaticDimensionIDs();
    }

    static String kind(int dimension) {
        return DimensionManager.getProviderType(dimension).getName();
    }

    static boolean several(int dimension) {
        return DimensionManager.getDimensions(DimensionManager.getProviderType(dimension)).length > 1;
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

    static List<Dimensions.Land> biomes() {
        List<Dimensions.Land> all = new ArrayList<>();
        for (Biome biome : Biome.REGISTRY) {
            ResourceLocation id = biome.getRegistryName();
            boolean vanilla = Names.vanilla(id);
            List<Dimensions.Spawn> spawns = new ArrayList<>();
            for (EnumCreatureType type : EnumCreatureType.values()) {
                for (Biome.SpawnListEntry spawn : biome.getSpawnableList(type)) {
                    ResourceLocation kind = EntityList.getKey(spawn.entityClass);
                    if (kind != null && spawn.itemWeight > 0 && !Names.vanilla(kind)) { // shortcut: vanilla's are left out, until Names has their names of 26.3
                        spawns.add(new Dimensions.Spawn(type == EnumCreatureType.MONSTER ? "monster" : type == EnumCreatureType.CREATURE ? "creature"
                                : type == EnumCreatureType.AMBIENT ? "ambient" : "water_creature", kind.toString(), spawn.itemWeight, spawn.minGroupCount, spawn.maxGroupCount));
                    }
                }
            }
            all.add(new Dimensions.Land(biome, vanilla, Sprites.safe(id.getNamespace()), Sprites.safe(id.getPath()), biome.getDefaultTemperature(), biome.getRainfall(),
                    biome.canRain() || biome.getEnableSnow(), biome.getWaterColorMultiplier(),
                    vanilla ? null : Dimensions.attempt("the grass of " + id, () -> biome.getGrassColorAtPos(BlockPos.ORIGIN)),
                    vanilla ? null : Dimensions.attempt("the leaves of " + id, () -> biome.getFoliageColorAtPos(BlockPos.ORIGIN)), spawns));
        }
        return all;
    }

    static Dimensions.Sky sky(BridgeWorld world) {
        WorldProvider p = world.provider;
        return new Dimensions.Sky(p.hasSkyLight(), p.isNether(), p.getMovementFactor(), p.getLightBrightnessTable()[0], p.getActualHeight(), p.getCloudHeight(),
                p.doesWaterVaporize(), p.canRespawnHere(), Dimensions.attempt("the fog of " + world.name, () -> color(p.getFogColor(0, 0))),
                Dimensions.attempt("the sky of " + world.name, () -> color(p.getSkyColor(new EntityItem(world), 0))));
    }

    private static int color(Vec3d c) {
        return (int) (c.x * 255) << 16 | (int) (c.y * 255) << 8 | (int) (c.z * 255);
    }

    static Object[] biomes(BridgeWorld world, int qx, int qz, int size) {
        return world.provider.getBiomeProvider().getBiomesForGeneration(null, qx, qz, size, size);
    }

    /** The new chunk's sections from the bottom up, each its blocks' names (x fastest, then z, then y), null where it is empty. */
    static List<IntFunction<String>> chunk(Object generator, int x, int z) {
        List<IntFunction<String>> all = new ArrayList<>();
        for (ExtendedBlockStorage section : terrain(generator, x, z)) {
            all.add(section == null || section.isEmpty() ? null : i -> Names.of(section.get(i & 15, i >> 8, i >> 4 & 15)));
        }
        return all;
    }

    static ExtendedBlockStorage[] terrain(Object generator, int x, int z) {
        return ((IChunkGenerator) generator).generateChunk(x, z).getBlockStorageArray();
    }

    /** Each world type's layout of the overworld: the biomes of the square of 32 by 32 quart cells at a place. */
    static void layouts(BridgeWorld world, java.util.function.Consumer<java.util.function.BiFunction<Integer, Integer, Object[]>> each) {
        net.minecraft.world.WorldType was = world.getWorldInfo().getTerrainType();
        try {
            for (net.minecraft.world.WorldType type : net.minecraft.world.WorldType.WORLD_TYPES) {
                if (type == null || type != net.minecraft.world.WorldType.DEFAULT && type.getClass().getName().startsWith("net.minecraft.")) {
                    continue;
                }
                try {
                    world.getWorldInfo().setTerrainType(type);
                    net.minecraft.world.biome.BiomeProvider provider = type.getBiomeProvider(world);
                    each.accept((x, z) -> provider.getBiomesForGeneration(null, x, z, 32, 32));
                } catch (RuntimeException | LinkageError e) {
                    Bridge.once("the layout of " + type.getName(), e);
                }
            }
        } finally {
            world.getWorldInfo().setTerrainType(was);
        }
    }

    static float height(Object biome) {
        return ((net.minecraft.world.biome.Biome) biome).getBaseHeight();
    }

    /** What a biome's ground is of: its top, or what is below that. */
    static String ground(Object biome, boolean top) {
        net.minecraft.world.biome.Biome b = (net.minecraft.world.biome.Biome) biome;
        String name = Names.of(top ? b.topBlock : b.fillerBlock);
        return name != null ? name : top ? "minecraft:grass_block" : "minecraft:dirt";
    }

    static ExtendedBlockStorage stone(int y) {
        ExtendedBlockStorage section = new ExtendedBlockStorage(y << 4, true);
        for (int i = 0; i < 4096; i++) {
            section.set(i & 15, i >> 8, i >> 4 & 15, net.minecraft.init.Blocks.STONE.getDefaultState());
        }
        return section;
    }

    static void populate(Object generator, int x, int z) {
        ((IChunkGenerator) generator).populate(x, z);
    }
}
