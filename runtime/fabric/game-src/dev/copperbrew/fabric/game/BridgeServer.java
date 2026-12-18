package dev.copperbrew.fabric.game;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.SavedDataStorage;

/**
 * The server a mod's code finds behind a {@link BridgeLevel}: Horizon runs the real one; this
 * answers what mods ask a server for. Its saved data (a mod's {@code SavedData}, such as Waystones'
 * list of waystones) is kept in {@code data/} of the folder Horizon names, as Minecraft keeps it in
 * the world's {@code data/}.
 *
 * <p>Allocated without a constructor, like {@link BridgeLevel}; the fields Minecraft's own final
 * methods read ({@code overworld()} reads {@code levels}) are set here.
 */
public class BridgeServer extends DedicatedServer {
    private SavedDataStorage storage;
    private RegistryAccess.Frozen registries;
    private net.minecraft.server.players.PlayerList players;

    @SuppressWarnings("unused")
    private BridgeServer() {
        super(null, null, null, null, null, null, null, null, null, null);
        throw new AssertionError("allocated by BridgeServer.create, never constructed");
    }

    static BridgeServer create(BridgeLevel overworld, Path folder, HolderLookup.Provider lookup) throws Exception {
        BridgeServer server = Allocate.instance(BridgeServer.class);
        Path data = folder.resolve("data");
        Files.createDirectories(data);
        server.storage = new SavedDataStorage(data, DataFixers.getDataFixer(), lookup);
        server.registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        Map<ResourceKey<Level>, ServerLevel> levels = new LinkedHashMap<>();
        levels.put(Level.OVERWORLD, overworld);
        set(server, "levels", levels);
        set(server, "savedDataStorage", server.storage);
        // No players yet: the bridge does not stand in for Horizon's players.
        server.players = Allocate.instance(net.minecraft.server.dedicated.DedicatedPlayerList.class);
        Field list = net.minecraft.server.players.PlayerList.class.getDeclaredField("players");
        list.setAccessible(true);
        list.set(server.players, new java.util.concurrent.CopyOnWriteArrayList<>());
        return server;
    }

    private static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        Field f = MinecraftServer.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    /** Writes the saved data that changed, as the server does when it saves the world. */
    void save() {
        storage.scheduleSave().join();
    }

    @Override
    public net.minecraft.server.dedicated.DedicatedPlayerList getPlayerList() {
        return (net.minecraft.server.dedicated.DedicatedPlayerList) players;
    }

    @Override
    public SavedDataStorage getDataStorage() {
        return storage;
    }

    @Override
    public RegistryAccess.Frozen registryAccess() {
        return registries;
    }

    @Override
    public ServerLevel getLevel(ResourceKey<Level> dimension) {
        return dimension == Level.OVERWORLD ? overworld() : null;
    }

    @Override
    public boolean isDedicatedServer() {
        return false;
    }
}
