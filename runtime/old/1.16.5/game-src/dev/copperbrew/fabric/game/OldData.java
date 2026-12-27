package dev.copperbrew.fabric.game;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.RegistryReadOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.ServerResources;
import net.minecraft.world.level.dimension.LevelStem;

/** Reads the mods' data packs the way Minecraft 1.16.5 does; HorizonExport keeps what comes out. */
final class OldData {
    private OldData() {
    }

    /** The registries data packs add to (biomes, features, dimension types), with what they add. */
    static RegistryAccess.RegistryHolder world(BridgeResources data) {
        RegistryAccess.RegistryHolder all = RegistryAccess.builtin();
        RegistryAccess.load(all, RegistryReadOps.create(JsonOps.INSTANCE, data, all));
        return all;
    }

    static Registry<LevelStem> dimensions(RegistryAccess all) {
        MappedRegistry<LevelStem> made = new MappedRegistry<>(Registry.LEVEL_STEM_REGISTRY, Lifecycle.stable());
        BridgeResources data = new BridgeResources("data");
        var ops = RegistryReadOps.create(JsonOps.INSTANCE, data, (RegistryAccess.RegistryHolder) all);
        for (ResourceLocation file : data.listResources("dimension", name -> name.endsWith(".json"))) {
            String path = file.getPath();
            ResourceLocation id = new ResourceLocation(file.getNamespace(), path.substring("dimension/".length(), path.length() - ".json".length()));
            try (var reader = new InputStreamReader(data.getResource(file).getInputStream(), StandardCharsets.UTF_8)) {
                JsonElement json = new JsonParser().parse(reader);
                made.register(ResourceKey.create(Registry.LEVEL_STEM_REGISTRY, id),
                        LevelStem.CODEC.parse(ops, json).getOrThrow(false, problem -> { }), Lifecycle.stable());
            } catch (java.io.IOException | RuntimeException e) {
                System.err.println("Copperbrew: dimension " + id + " not read: " + e);
            }
        }
        coded(made);
        return made;
    }

    /** The dimensions no data file says: until 1.18 a mod's code, or its library's, could add them as a server loads its levels. */
    static final java.util.Set<ResourceLocation> CODED = new java.util.LinkedHashSet<>();

    private static void coded(MappedRegistry<LevelStem> made) {
        try {
            var settings = world("world");
            BridgeServer server = BridgeServer.toAsk(settings);
            BridgeMixins.run(server, net.minecraft.server.MinecraftServer.class, "loadLevel");
            for (var entry : settings.worldGenSettings().dimensions().entrySet()) {
                ResourceLocation id = entry.getKey().location();
                if (!id.getNamespace().equals("minecraft") && made.get(id) == null) {
                    made.register(entry.getKey(), entry.getValue(), Lifecycle.stable());
                    CODED.add(id);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the dimensions mods add in code not read: " + e);
        }
    }

    /** Recipes, loot, tags and the rest a server loads; its tags become the game's. */
    static ServerResources server() {
        ServerResources made = Queued.run(later -> ServerResources.loadResources(java.util.List.of(new BridgePack()),
                net.minecraft.commands.Commands.CommandSelection.DEDICATED, 2, later, later));
        made.updateGlobals();
        return made;
    }

    /** A new world's settings. */
    static net.minecraft.world.level.storage.PrimaryLevelData world(String name) {
        RegistryAccess all = HorizonExport.registries();
        return new net.minecraft.world.level.storage.PrimaryLevelData(new net.minecraft.world.level.LevelSettings(name,
                net.minecraft.world.level.GameType.SURVIVAL, false, net.minecraft.world.Difficulty.NORMAL, true,
                new net.minecraft.world.level.GameRules(), net.minecraft.world.level.DataPackConfig.DEFAULT),
                net.minecraft.world.level.levelgen.WorldGenSettings.makeDefault(all.dimensionTypes(),
                        all.registryOrThrow(Registry.BIOME_REGISTRY), all.registryOrThrow(Registry.NOISE_GENERATOR_SETTINGS_REGISTRY)),
                Lifecycle.stable());
    }
}
