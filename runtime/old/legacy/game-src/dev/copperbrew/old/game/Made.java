package dev.copperbrew.old.game;

import com.google.gson.JsonObject;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/** Pictures the mods' code made (a hat's, a map, a skin): sent to Horizon the first time one is drawn, and again when it has changed. */
final class Made {
    /** The largest one sent, in pixels: Horizon has 4 MB for all of them. */
    private static final int MOST = 256 * 256;
    private static final long AGAIN = 1_000_000_000L;
    /** While the mods' models are exported: such a picture is then a file of its own, for the models that show it. */
    static Export export;
    private static final Map<Integer, Made> KNOWN = new HashMap<>();

    private long looked;
    private int[] size;
    private int shows;
    private String name;

    /** Horizon's name for the picture with this number for OpenGL, or null. */
    static String name(int id) {
        Made made = KNOWN.computeIfAbsent(id, k -> new Made());
        long now = System.nanoTime();
        if (made.size != null && now - made.looked < AGAIN) {
            return made.name;
        }
        made.looked = now;
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
        int[] size = {GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH), GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT)};
        if (size[0] <= 0 || size[1] <= 0 || size[0] * size[1] > MOST) {
            made.size = size;
            return made.name = null;
        }
        ByteBuffer pixels = BufferUtils.createByteBuffer(size[0] * size[1] * 4);
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
        GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
        byte[] rgba = new byte[pixels.capacity()];
        pixels.get(rgba);
        int shows = Arrays.hashCode(rgba);
        if (made.name == null || shows != made.shows || !Arrays.equals(size, made.size)) {
            made.shows = shows;
            if (export != null) {
                String path = "block/copperbrew/" + Pictures.VERSION + "/made/" + Integer.toHexString(shows) + "_" + size[0] + "_" + size[1];
                java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(size[0], size[1], java.awt.image.BufferedImage.TYPE_INT_ARGB);
                for (int i = 0; i < size[0] * size[1]; i++) {
                    image.setRGB(i % size[0], i / size[0], (rgba[i * 4 + 3] & 255) << 24 | (rgba[i * 4] & 255) << 16 | (rgba[i * 4 + 1] & 255) << 8 | rgba[i * 4 + 2] & 255);
                }
                export.file("assets/" + Export.namespace() + "/textures/" + path + ".png", Sprites.png(image));
                made.size = size;
                return made.name = Export.namespace() + ":" + path;
            }
            made.name = "copperbrew_bridge:made/" + Pictures.VERSION + "/" + id;
            JsonObject m = Bridge.tell("picture");
            m.addProperty("name", made.name);
            m.add("size", Bridge.array(size[0], size[1]));
            m.addProperty("rgba", Base64.getEncoder().encodeToString(rgba));
        }
        made.size = size;
        return made.name;
    }
}
