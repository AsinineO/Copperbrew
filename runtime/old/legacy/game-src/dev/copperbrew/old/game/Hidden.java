package dev.copperbrew.old.game;

import java.lang.reflect.Method;
import org.lwjgl.opengl.Display;

/** LWJGL 2 has no unseen windows: the game's is made far off the screen, then hidden. */
final class Hidden {
    private Hidden() {
    }

    static void window() {
        try {
            Method implementation = Display.class.getDeclaredMethod("getImplementation");
            implementation.setAccessible(true);
            Object display = implementation.invoke(null);
            Method hwnd = display.getClass().getDeclaredMethod("getHwnd");
            hwnd.setAccessible(true);
            Method show = display.getClass().getDeclaredMethod("showWindow", long.class, int.class);
            show.setAccessible(true);
            show.invoke(null, hwnd.invoke(display), 0); // SW_HIDE
        } catch (ReflectiveOperationException e) {
            System.err.println("Copperbrew: the old game's window stays off the screen: " + e); // not Windows
        }
    }
}
