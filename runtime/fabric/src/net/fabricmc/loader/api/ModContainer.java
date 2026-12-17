package net.fabricmc.loader.api;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import net.fabricmc.loader.api.metadata.ModMetadata;

/** One loaded mod. */
public interface ModContainer {
    ModMetadata getMetadata();

    List<Path> getRootPaths();

    Optional<Path> findPath(String file);

    Optional<ModContainer> getContainingMod();

    Collection<ModContainer> getContainedMods();
}
