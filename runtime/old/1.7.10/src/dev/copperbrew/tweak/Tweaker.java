package dev.copperbrew.tweak;

import net.minecraft.launchwrapper.LaunchClassLoader;
import cpw.mods.fml.common.launcher.FMLTweaker;

/**
 * Copperbrew's way into Forge: everything is set up as for a client, then Copperbrew's game side runs where Minecraft's own
 * main would. In a package of its own, which LaunchWrapper leaves out of the game's class loader.
 */
public final class Tweaker extends FMLTweaker {
    @Override
    public void injectIntoClassLoader(LaunchClassLoader loader) {
        super.injectIntoClassLoader(loader);
        loader.addClassLoaderExclusion("dev.copperbrew.old.Start");
        loader.registerTransformer("dev.copperbrew.tweak.Tips");
    }

    @Override
    public String getLaunchTarget() {
        // After every mod's own: Forge sends calls of a method that a mod opens to the mod's override only where it finds it private.
        net.minecraft.launchwrapper.Launch.classLoader.registerTransformer("dev.copperbrew.old.Opened");
        return "dev.copperbrew.old.game.Main";
    }
}
