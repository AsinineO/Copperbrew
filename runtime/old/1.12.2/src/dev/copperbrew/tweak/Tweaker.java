package dev.copperbrew.tweak;

import net.minecraft.launchwrapper.LaunchClassLoader;
import net.minecraftforge.fml.common.launcher.FMLTweaker;

/**
 * Copperbrew's way into Forge: everything is set up as for a client, then Copperbrew's game side runs where Minecraft's own
 * main would. In a package of its own, which LaunchWrapper leaves out of the game's class loader.
 */
public final class Tweaker extends FMLTweaker {
    @Override
    public void injectIntoClassLoader(LaunchClassLoader loader) {
        super.injectIntoClassLoader(loader);
        loader.addClassLoaderExclusion("dev.copperbrew.old.Start");
        loader.registerTransformer("dev.copperbrew.old.Opened");
    }

    @Override
    public String getLaunchTarget() {
        return "dev.copperbrew.old.game.Main";
    }
}
