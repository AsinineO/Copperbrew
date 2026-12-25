package dev.copperbrew.old;

import cpw.mods.modlauncher.api.ITransformingClassLoader;
import cpw.mods.modlauncher.api.ITransformingClassLoaderBuilder;
import java.util.concurrent.Callable;
import net.minecraftforge.fml.loading.FMLClientLaunchProvider;

/**
 * Copperbrew's way into Forge 1.16.5 (launch target "copperbrewclient"): everything is set up as for a
 * client, then Copperbrew's game side (the jar {@code copperbrew.game}) runs where Minecraft's own main would.
 *
 * <p>In bridge mode stdout carries the bridge's messages: all else written there goes to stderr.
 */
public final class Launch extends FMLClientLaunchProvider {
    private static final java.io.PrintStream OUT = new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true);

    public Launch() {
        if (Boolean.getBoolean("copperbrew.bridge")) {
            System.setOut(System.err);
        }
    }

    @Override
    public String name() {
        return "copperbrewclient"; // Mixin reads the side from this name
    }

    /** Copperbrew's game side is loaded as Minecraft is, with the mods' changes. */
    @Override
    public void configureTransformationClassLoader(ITransformingClassLoaderBuilder builder) {
        super.configureTransformationClassLoader(builder);
        builder.addTransformationPath(java.nio.file.Paths.get(System.getProperty("copperbrew.game")));
    }

    @Override
    public Callable<Void> launchService(String[] args, ITransformingClassLoader loader) {
        return () -> {
            beforeStart(loader);
            Patches.mayMiss();
            loader.addTargetPackageFilter(getPackagePredicate());
            Class<?> main = Class.forName("dev.copperbrew.old.game.Main", true, loader.getInstance());
            try {
                main.getMethod("main").invoke(null);
                if (Boolean.getBoolean("copperbrew.bridge")) {
                    main.getMethod("serve", java.io.InputStream.class, java.io.PrintStream.class).invoke(null, System.in, OUT);
                }
            } catch (java.lang.reflect.InvocationTargetException e) {
                System.err.println("FAILED  Copperbrew's game side");
                e.getCause().printStackTrace();
                System.exit(1);
            }
            Runtime.getRuntime().halt(0); // the unseen window is not taken down piece by piece
            return null;
        };
    }
}
