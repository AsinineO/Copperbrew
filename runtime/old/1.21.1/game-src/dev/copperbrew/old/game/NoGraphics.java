package dev.copperbrew.old.game;

import org.lwjgl.glfw.GLFW;
import org.lwjgl.system.Configuration;

/** An OpenGL that draws nothing (runtime/old/no-gl), in place of the graphics driver and its memory. */
final class NoGraphics {
    private NoGraphics() {
    }

    /** For the window made next, where the setting {@code when} is on: nobody reads what is drawn there. */
    static void use(String when) {
        String library = System.getProperty("copperbrew.noGraphics");
        if (library != null && Boolean.getBoolean(when)) {
            System.load(library); // GLFW asks for it by its name alone, and gets the one loaded
            Configuration.OPENGL_LIBRARY_NAME.set(library);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_CREATION_API, GLFW.GLFW_OSMESA_CONTEXT_API);
            GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_FORWARD_COMPAT, GLFW.GLFW_FALSE); // OSMesa has none
        }
    }
}
