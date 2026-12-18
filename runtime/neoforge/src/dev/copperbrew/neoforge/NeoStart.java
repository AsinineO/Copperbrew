package dev.copperbrew.neoforge;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.startup.StartupArgs;

/**
 * Copperbrew's NeoForge start: NeoForge's own loader (FML) builds its game, with NeoForge's patched
 * Minecraft and the mods in the game folder's {@code mods}, headless, as its server start does;
 * then Copperbrew's game side runs inside that game.
 *
 * <p>System properties: {@code copperbrew.neoforge.game} (the game folder), {@code libraryDirectory}
 * (NeoForge's library folder, as its installer made it). Arguments go to the game side.
 */
public final class NeoStart {
    private NeoStart() {
    }

    public static void main(String[] args) throws Throwable {
        // In bridge mode stdout carries the bridge's messages: everything else written to stdout
        // (NeoForge's and Minecraft's logs) goes to stderr from the start.
        java.io.PrintStream bridgeOut = new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true,
                java.nio.charset.StandardCharsets.UTF_8);
        if (Boolean.getBoolean("copperbrew.bridge")) {
            System.setOut(System.err);
        }
        Path game = Path.of(System.getProperty("copperbrew.neoforge.game", "."));
        String[] programArgs = {"--fml.neoForgeVersion", "26.3.0.119", "--fml.mcVersion", "26.3", "--fml.neoFormVersion", "1",
                "--gameDir", game.toString()};
        List<File> classpath = new ArrayList<>(Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(File::new).toList());
        StartupArgs startup = new StartupArgs(game, true, Dist.CLIENT, false, programArgs, new HashSet<>(), classpath,
                Thread.currentThread().getContextClassLoader());
        FMLLoader loader = FMLLoader.create(startup);
        ClassLoader inGame = loader.getCurrentClassLoader();
        Thread.currentThread().setContextClassLoader(inGame);
        Class<?> main = Class.forName("dev.copperbrew.neoforge.game.NeoMain", true, inGame);
        main.getMethod("main", String[].class).invoke(null, (Object) args);
        if (Boolean.getBoolean("copperbrew.bridge")) {
            try {
                main.getMethod("serve", java.io.InputStream.class, java.io.PrintStream.class).invoke(null, System.in, bridgeOut);
                // Horizon closed the bridge: end Minecraft's background threads with it.
                System.exit(0);
            } catch (java.lang.reflect.InvocationTargetException e) {
                System.err.println("FAILED  Horizon bridge");
                e.getCause().printStackTrace();
                System.exit(1);
            }
        }
    }
}
