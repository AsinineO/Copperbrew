package dev.copperbrew.compat;

import java.util.stream.Stream;

/** What a mod's own feature is set up with; 26.3's features hold it themselves. */
public interface FeatureConfiguration {
    NoneFeatureConfiguration NONE = NoneFeatureConfiguration.INSTANCE;

    default Stream<?> getSubFeatures() {
        return Stream.empty();
    }
}
