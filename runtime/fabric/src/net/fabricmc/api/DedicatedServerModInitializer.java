package net.fabricmc.api;

/** Copperbrew's Fabric front end: the entrypoint type of a mod's {@code server} entrypoints. */
@FunctionalInterface
public interface DedicatedServerModInitializer {
    void onInitializeServer();
}
