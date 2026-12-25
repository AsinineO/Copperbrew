package dev.copperbrew.since;

import java.util.Optional;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceKey;

/** What Minecraft 1.18 brought: a registry's entry with its name, so the bridge's own code reads the same. */
public record Holder<T>(T value, Optional<ResourceKey<T>> unwrapKey) {
    public static <T> Holder<T> of(Registry<T> registry, T value) {
        return new Holder<>(value, registry.getResourceKey(value));
    }
}
