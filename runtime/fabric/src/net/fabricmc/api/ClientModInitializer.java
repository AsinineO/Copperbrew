package net.fabricmc.api;

/** Copperbrew's Fabric front end: the entrypoint type of a mod's {@code client} entrypoints. */
@FunctionalInterface
public interface ClientModInitializer {
    void onInitializeClient();
}
