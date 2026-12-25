package dev.copperbrew.fabric;

import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;

/**
 * Runs the mods' entrypoints, as Fabric Loader does at start-up: every {@code main} entrypoint, then
 * every {@code client} or {@code server} one, mods after the mods they depend on. Each entrypoint
 * that fails is reported with its exception and the frames that led there, and the rest still run,
 * so one run shows everything that is missing.
 */
public final class Launch {
    private Launch() {}

    /** For checking the front end on the real JVM: prints {@link #run()}'s report. */
    public static void main(String[] args) {
        // Minecraft's bootstrap sends System.out to its log; the report goes to the real stdout.
        java.io.PrintStream out = System.out;
        String report = run();
        if (!Boolean.getBoolean("copperbrew.bridge")) {
            out.print(report);
            out.flush();
            return;
        }
        // Bridge mode: stdout carries the bridge's messages, so the report goes to stderr.
        System.err.print(report);
        System.err.flush();
        try {
            ClassLoader loader = gameLoader != null ? gameLoader : Launch.class.getClassLoader();
            Class.forName("dev.copperbrew.fabric.game.Bridge", true, loader)
                    .getMethod("serve", java.io.InputStream.class, java.io.PrintStream.class)
                    .invoke(null, System.in, out);
            // Horizon closed the bridge: end Minecraft's background threads with it.
            System.exit(0);
        } catch (Throwable e) {
            StringBuilder why = new StringBuilder("FAILED  Horizon bridge\n");
            describe(e instanceof java.lang.reflect.InvocationTargetException i ? i.getCause() : e, why);
            System.err.print(why);
            System.exit(1);
        }
    }

    private static ClassLoader gameLoader;

    /** Runs the entrypoints and returns a report, one line per entrypoint. */
    public static String run() {
        long start = System.nanoTime();
        Watchdog.startIfAsked();
        Sampler sampler = Sampler.startIfAsked();
        StringBuilder report = new StringBuilder();
        GameClassLoader game = GameClassLoader.fromProperty();
        gameLoader = game;
        if (game != null) {
            Thread.currentThread().setContextClassLoader(game);
        }
        CopperbrewLoader loader = CopperbrewLoader.instance();
        if (game == null) {
            CopperbrewLoader.warn("copperbrew.fabric.classpath is not set: game classes load from the VM's"
                    + " classpath, without mixins");
        }
        boolean mixin = false;
        ClassCache cache = null;
        if (game != null) {
            long t = System.nanoTime();
            AccessWidener widener = loader.accessWideners();
            game.useAccessWidener(widener);
            report.append(String.format("ok      access wideners: %d entries for %d classes%n", widener.size(),
                    widener.targets().size()));
            try {
                cache = PatchCache.open(loader);
            } catch (Exception e) {
                CopperbrewLoader.warn("class cache not used: " + e);
            }
            game.useCache(cache);
            if (cache != null && cache.complete()) {
                try {
                    int extras = PatchCache.restoreExtras(cache);
                    mixin = true;
                    report.append(String.format("ok      patched classes from the cache, Mixin not started"
                            + " (%d MixinExtras classes restored, %d ms)%n", extras, (System.nanoTime() - t) / 1_000_000));
                } catch (Throwable e) {
                    report.append("FAILED  reading the class cache\n");
                    describe(e, report);
                }
            } else {
                try {
                    int configs = MixinStart.start(game, loader);
                    mixin = true;
                    report.append(String.format("ok      Mixin started with %d configs (%d ms)%n", configs,
                            (System.nanoTime() - t) / 1_000_000));
                } catch (Throwable e) {
                    report.append("FAILED  Mixin start\n");
                    describe(e instanceof java.lang.reflect.InvocationTargetException i ? i.getCause() : e, report);
                }
            }
        }
        List<Mod> order = loader.ordered();
        List<String> ids = new ArrayList<>();
        for (Mod m : order) {
            if (m.jar.getNameCount() > 1) {
                ids.add(m.getId());
            }
        }
        report.append("mods, in start order: ").append(String.join(", ", ids)).append('\n');
        int[] counts = new int[2];
        try {
            GameStart.beforeEntrypoints(mixin);
            report.append("ok      Minecraft bootstrap, registries open\n");
        } catch (Throwable e) {
            report.append("FAILED  Minecraft bootstrap\n");
            describe(e instanceof java.lang.reflect.InvocationTargetException i ? i.getCause() : e, report);
        }
        String sideKey = loader.getEnvironmentType() == EnvType.SERVER ? "server" : "client";
        if (sideKey.equals("client")) {
            GameStart.beforeClientEntrypoints(); // a client is there for the main ones too
        }
        for (String key : new String[] {"main", sideKey}) {
            for (Mod mod : order) {
                for (String definition : mod.entrypoints(key)) {
                    runOne(key, mod, definition, report, counts);
                }
            }
        }
        try {
            GameStart.afterEntrypoints(mixin);
            report.append("ok      registries frozen and checked\n");
        } catch (Throwable e) {
            report.append("FAILED  registry freeze and checks\n");
            describe(e instanceof java.lang.reflect.InvocationTargetException i ? i.getCause() : e, report);
        }
        String export = System.getProperty("copperbrew.horizon.export");
        if (export != null && !export.isBlank()) {
            long t = System.nanoTime();
            try {
                ClassLoader gameLoader = game != null ? game : Launch.class.getClassLoader();
                Object summary = Class.forName("dev.copperbrew.fabric.game.HorizonExport", true, gameLoader)
                        .getMethod("write", String.class).invoke(null, export);
                report.append(String.format("ok      Horizon export: %s, written to %s (%d ms)%n", summary, export,
                        (System.nanoTime() - t) / 1_000_000));
            } catch (Throwable e) {
                report.append("FAILED  Horizon export\n");
                describe(e instanceof java.lang.reflect.InvocationTargetException i ? i.getCause() : e, report);
            }
        }
        if (cache != null && !cache.complete() && mixin) {
            long t = System.nanoTime();
            try {
                String what = PatchCache.finishFirstStart(cache);
                report.append(String.format("ok      %s (%d ms)%n", what, (System.nanoTime() - t) / 1_000_000));
            } catch (Throwable e) {
                report.append("FAILED  saving the class cache\n");
                describe(e, report);
            }
        }
        for (String p : dev.copperbrew.fabric.mixin.MixinLog.problems()) {
            report.append("mixin   ").append(p).append('\n');
        }
        for (String w : loader.warnings()) {
            report.append("warning ").append(w).append('\n');
        }
        if (sampler != null) {
            sampler.finish();
            report.append("ok      profile written to ").append(System.getProperty("copperbrew.profile")).append('\n');
        }
        report.append(counts[0]).append(" entrypoints ran, ").append(counts[1]).append(" failed, in ")
                .append((System.nanoTime() - start) / 1_000_000).append(" ms\n");
        return report.toString();
    }

    private static void runOne(String key, Mod mod, String definition, StringBuilder report, int[] counts) {
        long t = System.nanoTime();
        try {
            switch (key) {
                case "main" -> CopperbrewLoader.instance().create(mod, definition, ModInitializer.class).onInitialize();
                case "client" -> CopperbrewLoader.instance().create(mod, definition, ClientModInitializer.class).onInitializeClient();
                default -> CopperbrewLoader.instance().create(mod, definition, DedicatedServerModInitializer.class).onInitializeServer();
            }
            counts[0]++;
            report.append(String.format("ok      %-6s %-24s %s (%d ms)%n", key, mod.getId(), definition,
                    (System.nanoTime() - t) / 1_000_000));
        } catch (Throwable e) {
            counts[1]++;
            report.append(String.format("FAILED  %-6s %-24s %s (%d ms)%n", key, mod.getId(), definition,
                    (System.nanoTime() - t) / 1_000_000));
            describe(e, report);
        }
    }

    /** The exception and its causes, each with the frames that matter: the first few. */
    static void describe(Throwable e, StringBuilder report) {
        int depth = 0;
        for (Throwable c = e; c != null && depth < 4; c = c.getCause(), depth++) {
            report.append(depth == 0 ? "        " : "        caused by ").append(c).append('\n');
            StackTraceElement[] frames = c.getStackTrace();
            for (int i = 0; i < Math.min(6, frames.length); i++) {
                report.append("          at ").append(frames[i]).append('\n');
            }
        }
    }
}
