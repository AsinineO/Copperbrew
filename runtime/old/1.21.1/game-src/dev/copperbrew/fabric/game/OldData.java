package dev.copperbrew.fabric.game;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.ReloadableServerResources;
import net.minecraft.tags.TagKey;
import net.minecraft.tags.TagManager;
import net.minecraft.util.profiling.InactiveProfiler;

/** Reads the mods' data packs the way Minecraft 1.21.1 does; HorizonExport keeps what comes out. */
final class OldData {
    private OldData() {
    }

    /** The registries read from data packs: biomes, enchantments, damage types, the mods' own. */
    static RegistryAccess.Frozen world(BridgeResources data) {
        return RegistryDataLoader.load(data, RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY), worldRegistries());
    }

    /** Minecraft's own registries and the data packs' together, their tags filled in. */
    static RegistryAccess.Frozen all(BridgeResources data, RegistryAccess.Frozen world) {
        RegistryAccess.Frozen builtIn = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        RegistryAccess.Frozen all = new RegistryAccess.ImmutableRegistryAccess(
                Stream.concat(builtIn.registries(), world.registries())).freeze();
        try {
            // The tags come with the world's other data, as in the game: a mod may take part in their loading only
            // once for each time the registries were read.
            ReloadableServerResources loaded = load(data, world);
            loaded.updateRegistryTags();
            server = loaded;
            serverOf = world;
            return all;
        } catch (RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the world's data did not load, only its tags do: " + e);
        }
        TagManager tags = new TagManager(all);
        tags.reload(new net.minecraft.server.packs.resources.PreparableReloadListener.PreparationBarrier() {
            @Override
            public <T> java.util.concurrent.CompletableFuture<T> wait(T prepared) {
                return java.util.concurrent.CompletableFuture.completedFuture(prepared);
            }
        }, data, InactiveProfiler.INSTANCE, InactiveProfiler.INSTANCE, Runnable::run, Runnable::run).join();
        tags.getResult().forEach(found -> bind(all, found));
        return all;
    }

    private static <T> void bind(RegistryAccess all, TagManager.LoadResult<T> found) {
        all.registryOrThrow(found.key()).bindTags(found.tags().entrySet().stream().collect(Collectors.toUnmodifiableMap(
                e -> TagKey.create(found.key(), e.getKey()), e -> List.copyOf(e.getValue()))));
    }

    static List<HolderLookup.RegistryLookup<?>> lookups(RegistryAccess all) {
        return all.registries().<HolderLookup.RegistryLookup<?>>map(e -> e.value().asLookup()).toList();
    }

    static Registry<net.minecraft.world.level.dimension.LevelStem> dimensions(RegistryAccess all) {
        return RegistryDataLoader.load(new BridgeResources("data"), all, RegistryDataLoader.DIMENSION_REGISTRIES)
                .registryOrThrow(net.minecraft.core.registries.Registries.LEVEL_STEM);
    }

    private static net.minecraft.core.LayeredRegistryAccess<RegistryLayer> layers(RegistryAccess.Frozen world) {
        var layers = RegistryLayer.createRegistryAccess();
        return world == null ? layers : layers.replaceFrom(RegistryLayer.WORLDGEN, world);
    }

    static ReloadableServerRegistries.Holder loot(RegistryAccess.Frozen world) {
        return new ReloadableServerRegistries.Holder(ReloadableServerRegistries
                .reload(layers(world), new BridgeResources("data"), Runnable::run).join().compositeAccess());
    }

    private static ReloadableServerResources server;
    private static RegistryAccess.Frozen serverOf;

    static ReloadableServerResources server(BridgeResources data, RegistryAccess.Frozen world) {
        if (server != null && serverOf == world) {
            return server;
        }
        ReloadableServerResources made = load(data, world);
        made.updateRegistryTags();
        return made;
    }

    private static ReloadableServerResources load(BridgeResources data, RegistryAccess.Frozen world) {
        return Queued.run(later -> ReloadableServerResources.loadResources(data.serverData(), layers(world),
                net.minecraft.world.flag.FeatureFlags.REGISTRY.allFlags(),
                net.minecraft.commands.Commands.CommandSelection.DEDICATED, 2, later, later));
    }

    /** Minecraft's list of data-pack registries with the mods' own, which each loader keeps in its own place. */
    @SuppressWarnings("unchecked")
    private static List<RegistryDataLoader.RegistryData<?>> worldRegistries() {
        for (String place : new String[] {"net.neoforged.neoforge.registries.DataPackRegistriesHooks.getDataPackRegistries",
                "net.fabricmc.fabric.api.event.registry.DynamicRegistries.getDynamicRegistries"}) {
            int dot = place.lastIndexOf('.');
            try {
                return (List<RegistryDataLoader.RegistryData<?>>) Class.forName(place.substring(0, dot))
                        .getMethod(place.substring(dot + 1)).invoke(null);
            } catch (ReflectiveOperationException other) {
                // The other loader's.
            }
        }
        return RegistryDataLoader.WORLDGEN_REGISTRIES;
    }
}
