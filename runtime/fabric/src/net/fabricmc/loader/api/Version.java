package net.fabricmc.loader.api;

/** A mod's version. */
public interface Version extends Comparable<Version> {
    String getFriendlyString();

    static Version parse(String string) throws VersionParsingException {
        return dev.copperbrew.fabric.SimpleVersion.parse(string);
    }
}
