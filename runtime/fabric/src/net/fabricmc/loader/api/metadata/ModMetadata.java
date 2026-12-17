package net.fabricmc.loader.api.metadata;

import java.util.Optional;
import net.fabricmc.loader.api.Version;

/** What a mod's {@code fabric.mod.json} says about it. */
public interface ModMetadata {
    String getType();

    String getId();

    Version getVersion();

    String getName();

    String getDescription();

    Optional<String> getIconPath(int size);

    boolean containsCustomValue(String key);

    CustomValue getCustomValue(String key);
}
