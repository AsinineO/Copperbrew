package dev.copperbrew.old.game;

import com.mojang.authlib.properties.PropertyMap;
import com.mojang.blaze3d.platform.DisplayData;
import com.mojang.blaze3d.systems.RenderSystem;
import java.io.File;
import java.util.OptionalInt;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.main.GameConfig;
import net.minecraft.server.Bootstrap;
import net.minecraftforge.fml.loading.progress.EarlyProgressVisualization;
import org.lwjgl.glfw.GLFW;

/**
 * Minecraft 1.16.5's own client in a window nobody sees: the mods' models, textures, fonts and menus
 * load as they do in the real game, and Copperbrew reads what they draw.
 */
public final class Hidden {
    private Hidden() {
    }

    /** Starts the client and loads the mods and every resource; the calling thread is the client's from here on. */
    static Minecraft start() throws ReflectiveOperationException {
        hideWindow();
        Bootstrap.bootStrap();
        Bootstrap.validate();
        File folder = new File(System.getProperty("copperbrew.gameDir", ".")).getAbsoluteFile();
        PropertyMap none = new PropertyMap();
        RenderSystem.initRenderThread();
        RenderSystem.beginInitialization();
        Minecraft minecraft = new Minecraft(new GameConfig(
                new GameConfig.UserData(new User("Player", net.minecraft.world.entity.player.Player.createPlayerUUID("Player").toString(), "",
                        "legacy"), none, none, java.net.Proxy.NO_PROXY),
                new DisplayData(854, 480, OptionalInt.empty(), OptionalInt.empty(), false),
                new GameConfig.FolderData(folder, new File(folder, "resourcepacks"), new File(folder, "assets"), null),
                new GameConfig.GameData(false, "1.16.5", "release", false, false),
                new GameConfig.ServerData(null, 0)));
        RenderSystem.finishInitialization();
        var thread = dev.copperbrew.fabric.game.Names.declaredField(Minecraft.class, "gameThread");
        thread.setAccessible(true);
        thread.set(minecraft, Thread.currentThread());
        var frame = dev.copperbrew.fabric.game.Names.declaredMethod(Minecraft.class, "runTick", boolean.class);
        frame.setAccessible(true);
        while (minecraft.getOverlay() != null) {
            frame.invoke(minecraft, true);
        }
        return minecraft;
    }

    /** Forge makes the window through its loading picture: put ours, which shows nothing, in its place. */
    private static void hideWindow() throws ReflectiveOperationException {
        var place = EarlyProgressVisualization.class.getDeclaredField("visualization");
        place.setAccessible(true);
        place.set(EarlyProgressVisualization.INSTANCE, java.lang.reflect.Proxy.newProxyInstance(
                place.getType().getClassLoader(), new Class<?>[] {place.getType()}, (proxy, method, args) -> {
                    if (!method.getName().equals("handOffWindow")) {
                        return null;
                    }
                    GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
                    NoGraphics.use("copperbrew.bridge.helper"); // the main one reads its menus back from the graphics card
                    return GLFW.glfwCreateWindow(((IntSupplier) args[0]).getAsInt(), ((IntSupplier) args[1]).getAsInt(),
                            (CharSequence) ((Supplier<?>) args[2]).get(), ((LongSupplier) args[3]).getAsLong(), 0L);
                }));
    }
}
