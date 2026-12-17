package net.fabricmc.loader.api.metadata.version;

import java.util.function.Predicate;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;

/** A version range such as {@code >=0.160.5} or {@code ~26.3-}. */
public interface VersionPredicate extends Predicate<Version> {
    static VersionPredicate parse(String predicate) throws VersionParsingException {
        return dev.copperbrew.fabric.SimpleVersion.predicate(predicate);
    }
}
