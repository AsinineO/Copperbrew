package dev.copperbrew.old;

import net.minecraftforge.fml.loading.targets.ForgeClientLaunchHandler;

/**
 * Copperbrew's way into Forge 1.20.1 (launch target "copperbrewclient"): everything is set up as for a
 * client, then Copperbrew's game side runs where Minecraft's own main would.
 *
 * <p>In bridge mode stdout carries the bridge's messages: all else written there goes to stderr.
 */
public final class Launch extends ForgeClientLaunchHandler {
    private static final java.io.PrintStream OUT = new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true,
            java.nio.charset.StandardCharsets.UTF_8);

    public Launch() {
        if (Boolean.getBoolean("copperbrew.bridge")) {
            System.setOut(System.err);
        }
    }

    @Override
    public String name() {
        return "copperbrewclient"; // Mixin reads the side from this name
    }

    @Override
    public cpw.mods.modlauncher.api.ServiceRunner launchService(String[] args, ModuleLayer game) {
        if (Boolean.getBoolean("copperbrew.convert")) {
            Runtime.getRuntime().halt(0); // Connector has converted the Fabric mods by now
        }
        Patches.levels();
        return super.launchService(args, game);
    }

    @Override
    protected void clientService(String[] args, ModuleLayer game) throws Throwable {
        Patches.mayMiss();
        Class<?> main = Class.forName(game.findModule("copperbrew.old.game").orElseThrow(), "dev.copperbrew.old.game.Main");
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
    }
}
