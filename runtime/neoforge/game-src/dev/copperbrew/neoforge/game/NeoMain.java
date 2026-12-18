package dev.copperbrew.neoforge.game;

import java.util.Map;
import java.util.TreeMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.neoforged.neoforge.server.loading.ServerModLoader;

/**
 * Copperbrew's game side under NeoForge: Minecraft starts and the mods load as NeoForge's own
 * headless start does (version, bootstrap, mod loading), then Copperbrew works with the game.
 */
public final class NeoMain {
    private NeoMain() {
    }

    public static void main(String[] args) {
        long started = System.nanoTime();
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        ServerModLoader.load(false);
        System.out.println("NeoForge loaded the mods in " + (System.nanoTime() - started) / 1_000_000 + " ms; errors: "
                + ServerModLoader.hasErrors());
        count("blocks", BuiltInRegistries.BLOCK);
        count("items", BuiltInRegistries.ITEM);
        count("entity types", BuiltInRegistries.ENTITY_TYPE);
        count("block entity types", BuiltInRegistries.BLOCK_ENTITY_TYPE);
        count("feature types", BuiltInRegistries.FEATURE_TYPE);
        // The data and assets Copperbrew reads come from FML's own mod files, in its order:
        // Minecraft's, NeoForge's, then the mods'.
        java.util.List<java.nio.file.Path> sources = new java.util.ArrayList<>();
        for (var file : net.neoforged.fml.loading.FMLLoader.getCurrent().getLoadingModList().getModFiles()) {
            sources.add(file.getFile().getFilePath());
        }
        sources.sort(java.util.Comparator.comparingInt(p -> p.toString().contains("minecraft-client-patched") ? 0
                : p.toString().contains("neoforge-") ? 1 : 2));
        dev.copperbrew.fabric.game.BridgeResources.useSources(sources);
        String export = System.getProperty("copperbrew.horizon.export");
        if (export != null && !export.isBlank()) {
            long t = System.nanoTime();
            try {
                String summary = dev.copperbrew.fabric.game.HorizonExport.write(export);
                summary += ", " + DataConditions.addTo(java.nio.file.Path.of(export), sources);
                System.out.println("Horizon export: " + summary + ", written to " + export + " ("
                        + (System.nanoTime() - t) / 1_000_000 + " ms)");
            } catch (Exception e) {
                System.out.println("Horizon export FAILED");
                e.printStackTrace(System.out);
            }
        }
    }

    /** Serves Horizon's bridge until it closes, with the mods loaded as {@link #main} left them. */
    public static void serve(java.io.InputStream in, java.io.PrintStream out) throws Exception {
        dev.copperbrew.fabric.game.Bridge.serve(in, out);
    }

    private static void count(String what, Registry<?> registry) {
        Map<String, Integer> byNamespace = new TreeMap<>();
        for (var key : registry.keySet()) {
            byNamespace.merge(key.getNamespace(), 1, Integer::sum);
        }
        System.out.println(what + ": " + byNamespace);
    }
}
