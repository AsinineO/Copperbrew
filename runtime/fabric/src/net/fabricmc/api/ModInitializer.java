package net.fabricmc.api;

/** Copperbrew's Fabric front end: the entrypoint type of a mod's {@code main} entrypoints. */
@FunctionalInterface
public interface ModInitializer {
    void onInitialize();
}
