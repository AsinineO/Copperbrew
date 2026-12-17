package net.fabricmc.loader.impl.util.version;

import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;

/** Fabric Loader's internal parser, which Fabric API calls directly. */
public final class VersionPredicateParser {
    private VersionPredicateParser() {}

    public static VersionPredicate parse(String predicate) throws VersionParsingException {
        return dev.copperbrew.fabric.SimpleVersion.predicate(predicate);
    }
}
