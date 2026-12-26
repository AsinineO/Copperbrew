package dev.copperbrew.old.game;

import dev.copperbrew.fabric.game.Bridge;
import dev.copperbrew.fabric.game.BridgeResources;
import dev.copperbrew.fabric.game.HorizonExport;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.neoforged.fml.ModLoader;
import net.neoforged.fml.loading.FMLLoader;

/** Copperbrew's game side in Minecraft 1.21.1 with NeoForge: the mods, then what Horizon needs to know of them. */
public final class Main {
    private Main() {
    }

    public static void main() throws Exception {
        long started = System.nanoTime();
        Hidden.start();
        System.out.println("NeoForge 1.21.1 loaded the mods in " + (System.nanoTime() - started) / 1_000_000 + " ms; errors: "
                + ModLoader.hasErrors());
        ModLoader.getLoadingIssues().forEach(issue -> System.out.println("  " + issue));
        count("blocks", BuiltInRegistries.BLOCK);
        count("items", BuiltInRegistries.ITEM);
        count("entity types", BuiltInRegistries.ENTITY_TYPE);
        List<Path> sources = new ArrayList<>();
        try (var files = java.nio.file.Files.walk(Path.of(System.getProperty("libraryDirectory"), "net", "minecraft", "client"))) {
            files.filter(p -> p.toString().endsWith("-extra.jar")).forEach(sources::add); // Minecraft's own data and textures
        }
        for (var file : FMLLoader.getLoadingModList().getModFiles()) {
            sources.add(onDisk(file.getFile().getFilePath()));
        }
        // Minecraft's own files, then the loader's, then the mods'.
        sources.sort(Comparator.comparingInt(p -> p.toString().contains("client-") ? 0 : p.toString().contains("neoforge-2") ? 1 : 2));
        BridgeResources.useSources(sources);
        String export = System.getProperty("copperbrew.horizon.export");
        if (export != null && !export.isBlank()) {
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
        Path copy = java.nio.file.Files.createDirectories(Path.of(System.getProperty("copperbrew.gameDir", "."), "nested")).resolve(file.getFileName().toString()).toAbsolutePath();
        java.nio.file.Files.write(copy, java.nio.file.Files.readAllBytes(file));
        return copy;
    }

    public static void serve(java.io.InputStream in, java.io.PrintStream out) throws Exception {
        Bridge.serverCreated = server -> {
            try {
                var field = net.neoforged.neoforge.server.ServerLifecycleHooks.class.getDeclaredField("currentServer");
                field.setAccessible(true);
                field.set(null, server);
            } catch (ReflectiveOperationException e) {
                System.err.println("Copperbrew: the running server not recorded for NeoForge's mods: " + e);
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
