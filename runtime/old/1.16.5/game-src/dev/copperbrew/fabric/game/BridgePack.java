package dev.copperbrew.fabric.game;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.metadata.MetadataSectionSerializer;

/** {@link BridgeResources}' data as one pack: Minecraft 1.16.5's server loads packs, not a manager. */
final class BridgePack implements PackResources {
    private final BridgeResources data = new BridgeResources("data");

    @Override
    public InputStream getRootResource(String name) throws IOException {
        throw new java.io.FileNotFoundException(name);
    }

    @Override
    public InputStream getResource(PackType type, ResourceLocation id) throws IOException {
        return data.getResource(id).getInputStream();
    }

    @Override
    public Collection<ResourceLocation> getResources(PackType type, String namespace, String folder, int depth, Predicate<String> filter) {
        return type != PackType.SERVER_DATA ? Set.of() : data.listResources(folder, filter).stream()
                .filter(id -> id.getNamespace().equals(namespace)).collect(Collectors.toList());
    }

    @Override
    public boolean hasResource(PackType type, ResourceLocation id) {
        return type == PackType.SERVER_DATA && data.hasResource(id);
    }

    @Override
    public Set<String> getNamespaces(PackType type) {
        return type == PackType.SERVER_DATA ? data.getNamespaces() : Set.of();
    }

    @Override
    public <T> T getMetadataSection(MetadataSectionSerializer<T> section) {
        return null;
    }

    @Override
    public String getName() {
        return "copperbrew";
    }

    @Override
    public void close() {
    }
}
