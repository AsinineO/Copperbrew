package dev.copperbrew.old.game;

import com.mojang.authlib.properties.PropertyMap;
import java.io.File;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.client.main.GameConfiguration;
import net.minecraft.util.Session;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Loader;

/** Copperbrew's game side in Minecraft 1.12.2 with Forge: the game itself in a window nobody sees, then what Horizon needs to know of its mods. */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) {
        try {
            start();
        } catch (Throwable e) {
            System.err.println("FAILED  Copperbrew's game side");
            e.printStackTrace();
            FMLCommonHandler.instance().exitJava(1, true);
        }
        FMLCommonHandler.instance().exitJava(0, true); // the unseen window is not taken down piece by piece
    }

    private static void start() throws Exception {
        long started = System.nanoTime();
        File folder = new File(System.getProperty("copperbrew.gameDir", ".")).getAbsoluteFile();
        // Forge's loading picture would be a window of its own.
        Path splash = folder.toPath().resolve("config/splash.properties");
        Files.createDirectories(splash.getParent());
        Files.write(splash, "enabled=false\n".getBytes(StandardCharsets.ISO_8859_1));
        Path options = folder.toPath().resolve("options.txt");
        if (!Files.exists(options)) {
            Files.write(options, "realmsNotifications:false\n".getBytes(StandardCharsets.UTF_8));
        }
        org.lwjgl.opengl.Display.setLocation(-32000, -32000);
        PropertyMap none = new PropertyMap();
        Minecraft minecraft = new Minecraft(new GameConfiguration(
                new GameConfiguration.UserInformation(new Session("Player", "00000000000000000000000000000000", "", "legacy"), none, none, Proxy.NO_PROXY),
                new GameConfiguration.DisplayInformation(854, 480, false, false),
                new GameConfiguration.FolderInformation(folder, new File(folder, "resourcepacks"), new File(System.getProperty("copperbrew.assets")), "1.12.2"),
                new GameConfiguration.GameInformation(false, "1.12.2", "release"),
                new GameConfiguration.ServerInformation(null, 0)));
        minecraft.running = true;
        minecraft.init();
        Hidden.window();
        // Minecraft lists its languages in a file that comes with its sounds, which are not here.
        minecraft.getLanguageManager().languageMap.computeIfAbsent("en_us", k -> new net.minecraft.client.resources.Language("en_us", "US", "English", false));
        System.out.println("Forge 1.12.2 loaded " + Loader.instance().getActiveModList().size() + " mods in " + (System.nanoTime() - started) / 1_000_000 + " ms");
        // The server side has a thread of its own, by which the mods tell the sides apart; this one is the client's.
        Throwable[] failed = {null};
        Thread server = new Thread(net.minecraftforge.fml.common.thread.SidedThreadGroups.SERVER, () -> {
            try {
                BridgeServer.open(new File(System.getProperty("copperbrew.bridge.data", folder + "/bridge")));
                String export = System.getProperty("copperbrew.horizon.export");
                if (export != null) {
                    long from = System.nanoTime();
                    String made = Export.write(new File(export));
                    System.out.println("Horizon export: " + made + ", written to " + export + " (" + (System.nanoTime() - from) / 1_000_000 + " ms)");
                }
                if (Boolean.getBoolean("copperbrew.bridge")) {
                    Bridge.serve();
                }
            } catch (Throwable e) {
                failed[0] = e;
            } finally {
                Sides.end();
            }
        }, "Server thread");
        Sides.client = Thread.currentThread();
        Sides.server = server;
        Client.install(minecraft);
        net.minecraft.entity.Entity.nextEntityID = 1 << 30; // never one of Horizon's
        server.start();
        Sides.serveClient();
        if (failed[0] != null) {
            throw new IllegalStateException("the server side", failed[0]);
        }
    }
}
