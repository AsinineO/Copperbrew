package dev.copperbrew.fabric.game;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import java.nio.ByteBuffer;
import java.util.function.Consumer;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/**
 * A mod's screen as a picture. Before Minecraft 1.20 screens draw straight to the graphics card, each in its own
 * way, so the screen is drawn for real in the window nobody sees and read back, as {@link GuiOps} rectangles of
 * one colour each. It is drawn over black and over white: the difference is how much shows through.
 *
 * <p>shortcut: one pixel a GUI pixel, so blocks in slots are as coarse as at GUI scale 1; draw at two with
 * the ops' pose halved when that looks poor.
 */
final class BridgeGraphics {
    private static RenderTarget target;

    private BridgeGraphics() {
    }

    static void draw(GuiOps out, int width, int height, Consumer<PoseStack> screen) {
        if (target == null || target.width != width || target.height != height) {
            if (target != null) {
                target.destroyBuffers();
            }
            target = new RenderTarget(width, height, true, false);
        }
        int[] black = pixels(width, height, 0f, screen);
        int[] white = pixels(width, height, 1f, screen);
        int[] all = new int[width * height];
        for (int i = 0; i < all.length; i++) {
            all[i] = seen(black[i], white[i]);
        }
        rectangles(all, width, height, out);
    }

    private static int[] pixels(int width, int height, float back, Consumer<PoseStack> screen) {
        target.setClearColor(back, back, back, 1f);
        target.clear(false);
        target.bindWrite(true);
        RenderSystem.matrixMode(GL11.GL_PROJECTION);
        RenderSystem.pushMatrix();
        RenderSystem.loadIdentity();
        RenderSystem.ortho(0, width, height, 0, 1000, 3000);
        RenderSystem.matrixMode(GL11.GL_MODELVIEW);
        RenderSystem.pushMatrix();
        RenderSystem.loadIdentity();
        RenderSystem.translatef(0f, 0f, -2000f);
        com.mojang.blaze3d.platform.Lighting.setupFor3DItems();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.enableAlphaTest();
        RenderSystem.defaultAlphaFunc();
        RenderSystem.color4f(1f, 1f, 1f, 1f);
        try {
            screen.accept(new PoseStack());
        } finally {
            RenderSystem.matrixMode(GL11.GL_PROJECTION);
            RenderSystem.popMatrix();
            RenderSystem.matrixMode(GL11.GL_MODELVIEW);
            RenderSystem.popMatrix();
        }
        ByteBuffer read = BufferUtils.createByteBuffer(width * height * 4);
        target.bindWrite(true);
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
        GL11.glReadPixels(0, 0, width, height, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, read);
        target.unbindWrite();
        int[] out = new int[width * height];
        for (int y = 0; y < height; y++) { // the card's rows go up
            for (int x = 0; x < width; x++) {
                int i = ((height - 1 - y) * width + x) * 4;
                out[y * width + x] = (read.get(i) & 255) << 16 | (read.get(i + 1) & 255) << 8 | read.get(i + 2) & 255;
            }
        }
        return out;
    }

    /** The colour, with its alpha, that gives {@code black} over black and {@code white} over white. */
    static int seen(int black, int white) {
        int through = 0;
        for (int shift = 0; shift <= 16; shift += 8) {
            through = Math.max(through, (white >> shift & 255) - (black >> shift & 255));
        }
        int alpha = 255 - through;
        if (alpha < 4) {
            return 0;
        }
        int out = alpha << 24;
        for (int shift = 0; shift <= 16; shift += 8) {
            out |= Math.min(255, (black >> shift & 255) * 255 / alpha) << shift;
        }
        return out;
    }

    /** The picture as rectangles: each row's runs of one colour, joined with the same run in the rows below. */
    static void rectangles(int[] all, int width, int height, GuiOps out) {
        boolean[] done = new boolean[all.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int color = all[y * width + x];
                if (color == 0 || done[y * width + x]) {
                    continue;
                }
                int end = x + 1;
                while (end < width && all[y * width + end] == color && !done[y * width + end]) {
                    end++;
                }
                int below = y + 1;
                while (below < height && same(all, done, below * width + x, below * width + end, color)) {
                    below++;
                }
                for (int row = y; row < below; row++) {
                    java.util.Arrays.fill(done, row * width + x, row * width + end, true);
                }
                out.fill(x, y, end, below, color);
                x = end - 1;
            }
        }
    }

    private static boolean same(int[] all, boolean[] done, int from, int to, int color) {
        for (int i = from; i < to; i++) {
            if (all[i] != color || done[i]) {
                return false;
            }
        }
        return true;
    }
}
