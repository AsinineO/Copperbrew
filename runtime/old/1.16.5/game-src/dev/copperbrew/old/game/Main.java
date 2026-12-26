package dev.copperbrew.old.game;

import dev.copperbrew.fabric.game.Bridge;
import dev.copperbrew.fabric.game.BridgeResources;
import dev.copperbrew.fabric.game.HorizonExport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.Registry;
import net.minecraftforge.fml.ModLoader;
import net.minecraftforge.fml.loading.FMLLoader;

/** Copperbrew's game side in Minecraft 1.16.5 with Forge: the mods, then what Horizon needs to know of them. */
public final class Main {
    private Main() {
    }

    public static void main() throws Exception {
        long started = System.nanoTime();
        Hidden.start();
        System.out.println("Forge 1.16.5 loaded the mods in " + (System.nanoTime() - started) / 1_000_000 + " ms; loading finished: "
                + ModLoader.isLoadingStateValid());
        count("blocks", Registry.BLOCK);
        count("items", Registry.ITEM);
        count("entity types", Registry.ENTITY_TYPE);
        List<Path> sources = new ArrayList<>();
        for (Path path : FMLLoader.getMCPaths()) { // Minecraft's own data and textures
            if (Files.isRegularFile(path)) {
                sources.add(path);
            }
        }
        sources.add(FMLLoader.getForgePath());
        for (var file : FMLLoader.getLoadingModList().getModFiles()) {
            sources.add(onDisk(file.getFile().getFilePath()));
        }
        BridgeResources.useSources(new ArrayList<>(new java.util.LinkedHashSet<>(sources)));
        String export = System.getProperty("copperbrew.horizon.export");
        if (export != null && !export.trim().isEmpty()) {
            long t = System.nanoTime();
            System.out.println("Horizon export: " + HorizonExport.write(export) + ", written to " + export + " ("
                    + (System.nanoTime() - t) / 1_000_000 + " ms)");
        }
    }

    /** The file itself, or a copy of one packed inside another mod. */
    private static Path onDisk(Path file) throws java.io.IOException {
        if (file.getFileSystem() == java.nio.file.FileSystems.getDefault()) {
            return file;
        }
        Path copy = Files.createDirectories(Paths.get(System.getProperty("copperbrew.gameDir", "."), "nested")).resolve(file.getFileName().toString()).toAbsolutePath();
        Files.write(copy, Files.readAllBytes(file));
        return copy;
    }

    public static void serve(java.io.InputStream in, java.io.PrintStream out) throws Exception {
        Bridge.serverCreated = server -> {
            try {
                var field = net.minecraftforge.fml.server.ServerLifecycleHooks.class.getDeclaredField("currentServer");
                field.setAccessible(true);
                field.set(null, server);
            } catch (ReflectiveOperationException e) {
                System.err.println("Copperbrew: the running server not recorded for Forge's mods: " + e);
            }
        };
        Bridge.settled = dev.copperbrew.fabric.game.Lean::now;
        Bridge.serve(in, out);
    }

    private static void count(String what, Registry<?> registry) {
        Map<String, Integer> byNamespace = new TreeMap<>();
        registry.keySet().forEach(key -> byNamespace.merge(key.getNamespace(), 1, Integer::sum));
        System.out.println(what + ": " + byNamespace);
    }
}
