package dev.copperbrew.compat;

import java.util.stream.Stream;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackMetadataResources;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.repository.Pack;

/** What a mod's own opener of a built-in pack implements: 26.1 asked for a first pack and a full one. */
public interface OldPackSupplier extends Pack.ResourcesSupplier {
    PackResources openPrimary(PackLocationInfo location);

    PackResources openFull(PackLocationInfo location, Pack.Metadata metadata);

    @Override
    default PackMetadataResources openMetadata(PackLocationInfo location) {
        return openPrimary(location);
    }

    @Override
    default Stream<PackResources> openResources(PackLocationInfo location, Pack.Metadata metadata) {
        return Stream.of(openFull(location, metadata));
    }
}
