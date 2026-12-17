package net.fabricmc.loader.api;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;

/**
 * Copperbrew's Fabric front end: the loader as mods see it. The methods are those mods call, with
 * Fabric Loader's names and descriptors; {@link dev.copperbrew.fabric.CopperbrewLoader} implements
 * them.
 */
public interface FabricLoader {
    static FabricLoader getInstance() {
        return dev.copperbrew.fabric.CopperbrewLoader.instance();
    }

    <T> List<T> getEntrypoints(String key, Class<T> type);

    <T> List<EntrypointContainer<T>> getEntrypointContainers(String key, Class<T> type);

    MappingResolver getMappingResolver();

    Optional<ModContainer> getModContainer(String id);

    Collection<ModContainer> getAllMods();

    boolean isModLoaded(String id);

    boolean isDevelopmentEnvironment();

    EnvType getEnvironmentType();

    Object getGameInstance();

    Path getGameDir();

    Path getConfigDir();

    String[] getLaunchArguments(boolean sanitize);
}
