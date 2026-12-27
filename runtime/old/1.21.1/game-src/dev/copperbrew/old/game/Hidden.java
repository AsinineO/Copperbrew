package dev.copperbrew.old.game;

import java.io.File;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import com.mojang.authlib.properties.PropertyMap;
import com.mojang.blaze3d.platform.DisplayData;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.main.GameConfig;
import net.minecraft.server.Bootstrap;
import org.lwjgl.glfw.GLFW;

/**
 * Minecraft 1.21.1's own client in a window nobody sees: the mods' models, textures, fonts and menus
 * load as they do in the real game, and Copperbrew reads what they draw.
 */
public final class Hidden {
    private static Method makesWindow;

    private Hidden() {
    }

    /** Starts the client and loads the mods and every resource; the calling thread is the client's from here on. */
    static Minecraft start() throws ReflectiveOperationException {
        hideWindow();
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Bootstrap.validate();
        File folder = new File(System.getProperty("copperbrew.gameDir", ".")).getAbsoluteFile();
        PropertyMap none = new PropertyMap();
        RenderSystem.initRenderThread();
        RenderSystem.beginInitialization();
        Minecraft minecraft = new Minecraft(new GameConfig(
                new GameConfig.UserData(new User("Player", net.minecraft.core.UUIDUtil.createOfflinePlayerUUID("Player"), "",
                        Optional.empty(), Optional.empty(), User.Type.LEGACY), none, none, java.net.Proxy.NO_PROXY),
                new DisplayData(854, 480, OptionalInt.empty(), OptionalInt.empty(), false),
                new GameConfig.FolderData(folder, new File(folder, "resourcepacks"), new File(folder, "assets"), null),
                new GameConfig.GameData(false, "1.21.1", "release", false, false),
                new GameConfig.QuickPlayData(null, null, null, null)));
        RenderSystem.finishInitialization();
        var thread = Minecraft.class.getDeclaredField("gameThread");
        thread.setAccessible(true);
        thread.set(minecraft, Thread.currentThread());
        Method frame = Minecraft.class.getDeclaredMethod("runTick", boolean.class);
        frame.setAccessible(true);
        while (minecraft.getOverlay() != null) {
            frame.invoke(minecraft, true);
        }
        return minecraft;
    }

    /** NeoForge makes the window through a method it looks up by name: put ours before it. */
    private static void hideWindow() throws ReflectiveOperationException {
        var place = Class.forName("net.neoforged.fml.loading.ImmediateWindowHandler$DummyProvider").getDeclaredField("NV_HANDOFF");
        place.setAccessible(true);
        makesWindow = (Method) place.get(null);
        place.set(null, Hidden.class.getMethod("window", IntSupplier.class, IntSupplier.class, Supplier.class, LongSupplier.class));
    }

    public static LongSupplier window(IntSupplier width, IntSupplier height, Supplier<String> title, LongSupplier monitor)
            throws ReflectiveOperationException {
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        NoGraphics.use("copperbrew.bridge");
        return (LongSupplier) makesWindow.invoke(null, width, height, title, monitor);
    }
}
