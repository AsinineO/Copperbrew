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
        // Client set-up events fire while mods load (the loader runs as a client): mods find
        // Minecraft's client there, so its stand-ins come first.
        dev.copperbrew.fabric.game.BridgeClient.installEarly();
        ServerModLoader.load(false);
        try {
            dev.copperbrew.compat.OldType.settle();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        // The client's payload handlers (NeoForge's own, such as opening a menu's screen, and the
        // mods' client-only ones), which a client registers when it starts.
        try {
            net.neoforged.neoforge.client.network.registration.ClientNetworkRegistry.setup();
        } catch (RuntimeException | LinkageError e) {
            System.out.println("Copperbrew: client payload handlers not registered: " + e);
        }
        // The mods' screens for their menus (NeoForge's RegisterMenuScreensEvent, which a client
        // fires as it starts): opening a menu makes its screen from them.
        try {
            net.minecraft.client.gui.screens.MenuScreens.init();
        } catch (RuntimeException | LinkageError e) {
            System.out.println("Copperbrew: the mods' menu screens not registered: " + e);
        }
        // The client registries NeoForge fills as a client starts (ClientHooks.initClientHooks and
        // the model loader's set-up), each by an event the mods answer: their model loaders (block
        // models of a mod's own kind), client extensions, tooltip parts, item decorations and
        // colour resolvers. Each step on its own, so one that fails leaves the others.
        for (String step : java.util.List.of(
                "net.neoforged.neoforge.client.extensions.common.ClientExtensionsManager.init",
                "net.neoforged.neoforge.client.ClientHooks.initClientRegistries",
                "net.neoforged.neoforge.client.model.UnbakedModelParser.init",
                "net.neoforged.neoforge.client.gui.ClientTooltipComponentManager.init",
                "net.neoforged.neoforge.client.ItemDecoratorHandler.init",
                "net.neoforged.neoforge.client.ColorResolverManager.init")) {
            int dot = step.lastIndexOf('.');
            try {
                Class.forName(step.substring(0, dot)).getMethod(step.substring(dot + 1)).invoke(null);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                Throwable cause = e instanceof java.lang.reflect.InvocationTargetException ite ? ite.getCause() : e;
                System.out.println("Copperbrew: client set-up step " + step + " failed: " + cause);
            }
        }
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
        String probe = System.getProperty("copperbrew.probe.dimension");
        if (probe != null) {
            try {
                probeDimension(probe);
            } catch (Exception | LinkageError e) {
                e.printStackTrace(System.out);
            }
        }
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

    /** A check from the command line: asks the bridge for chunks of a mod dimension and prints the answers' size. */
    private static void probeDimension(String dimension) throws Exception {
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            lines.append("{\"op\":\"chunk\",\"dim\":\"").append(dimension).append("\",\"seed\":12345,\"x\":").append(i)
                    .append(",\"z\":0}\n");
            lines.append("{\"op\":\"biomes\",\"dim\":\"").append(dimension).append("\",\"seed\":12345,\"qx\":").append(i * 4)
                    .append(",\"qz\":0,\"size\":16}\n");
        }
        int reach = Integer.getInteger("copperbrew.probe.structures", 0);
        for (int x = -reach; x <= reach && reach > 0; x++) {
            for (int z = -reach; z <= reach; z++) {
                lines.append("{\"op\":\"structure\",\"structure\":\"*\",\"dim\":\"").append(dimension)
                        .append("\",\"seed\":12345,\"x\":").append(x).append(",\"z\":").append(z).append("}\n");
            }
        }
        java.io.ByteArrayOutputStream answers = new java.io.ByteArrayOutputStream();
        long t = System.nanoTime();
        serve(new java.io.ByteArrayInputStream(lines.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                new java.io.PrintStream(answers, true, java.nio.charset.StandardCharsets.UTF_8));
        System.out.println("probe: 4 chunks and their biomes in " + (System.nanoTime() - t) / 1_000_000 + " ms");
        for (String line : answers.toString(java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
            if (!line.startsWith("{")) {
                System.out.println("probe line: " + line);
                continue;
            }
            var answer = com.google.gson.JsonParser.parseString(line).getAsJsonObject();
            if (answer.has("names")) {
                if (!answer.getAsJsonArray("names").isEmpty()) {
                    System.out.println("probe structures: " + answer.getAsJsonArray("names"));
                }
                continue;
            }
            if (answer.has("sections")) {
                java.util.Set<String> blocks = new java.util.TreeSet<>();
                answer.getAsJsonArray("sections").forEach(e -> e.getAsJsonObject().getAsJsonArray("palette")
                        .forEach(n -> blocks.add(n.getAsString().replaceAll("\\[.*", ""))));
                System.out.println("probe chunk: " + answer.getAsJsonArray("sections").size() + " sections, blocks " + blocks);
            } else {
                System.out.println("probe answer: " + (line.length() > 300 ? line.substring(0, 300) + "..." : line));
            }
        }
    }

    /** Serves Horizon's bridge until it closes, with the mods loaded as {@link #main} left them. */
    public static void serve(java.io.InputStream in, java.io.PrintStream out) throws Exception {
        // NeoForge's mods find the running server through ServerLifecycleHooks: the bridge's is it.
        dev.copperbrew.fabric.game.Bridge.serverCreated = server -> {
            try {
                var field = net.neoforged.neoforge.server.ServerLifecycleHooks.class.getDeclaredField("currentServer");
                field.setAccessible(true);
                field.set(null, server);
            } catch (ReflectiveOperationException e) {
                System.err.println("Copperbrew: the running server not recorded for NeoForge's mods: " + e);
            }
        };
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
