package dev.copperbrew.fabric.game;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix3x2f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/**
 * A mod's screen as a picture. Before Minecraft 1.20 screens draw straight to the graphics card, each in its own
 * way, so the screen is drawn for real in the window nobody sees and read back, as {@link GuiOps} rectangles of
 * one colour each. It is drawn over black and over white: the difference is how much shows through. Items are
 * Horizon's to draw, between what the screen draws before its last item and after it.
 *
 * <p>shortcut: one pixel a GUI pixel; draw at two with the ops' pose halved when that looks poor.
 */
final class BridgeGraphics {
    /** What a screen draws up to its last item, and what comes over the items (tooltips). */
    private static RenderTarget under;
    private static RenderTarget over;

    private BridgeGraphics() {
    }

    static void draw(GuiOps out, int width, int height, Consumer<PoseStack> screen) {
        if (under == null || under.width != width || under.height != height) {
            if (under != null) {
                under.destroyBuffers();
                over.destroyBuffers();
            }
            under = new RenderTarget(width, height, true, false);
            over = new RenderTarget(width, height, true, false);
        }
        int[][] black = pixels(width, height, 0f, screen);
        if (count != last) { // more or fewer items than the last frame: it was split at the wrong one
            last = count;
            black = pixels(width, height, 0f, screen);
        }
        var drawn = items.ops();
        int[][] white = pixels(width, height, 1f, screen);
        layer(black[0], white[0], width, height, out);
        out.ops().addAll(drawn);
        if (last > 0) {
            layer(black[1], white[1], width, height, out);
        }
    }

    private static void layer(int[] black, int[] white, int width, int height, GuiOps out) {
        int[] all = new int[width * height];
        for (int i = 0; i < all.length; i++) {
            all[i] = seen(black[i], white[i]);
        }
        rectangles(all, width, height, out);
    }

    /** What the screen draws up to its last item, and after it, over {@code back}; its items go to {@link #items}. */
    private static int[][] pixels(int width, int height, float back, Consumer<PoseStack> screen) {
        items = new GuiOps(BridgeGraphics::pose);
        count = 0;
        over.setClearColor(back, back, back, 1f);
        over.clear(false);
        under.setClearColor(back, back, back, 1f);
        under.clear(false);
        under.bindWrite(true);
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
        drawing = true;
        try {
            screen.accept(new PoseStack());
        } finally {
            drawing = false;
            RenderSystem.matrixMode(GL11.GL_PROJECTION);
            RenderSystem.popMatrix();
            RenderSystem.matrixMode(GL11.GL_MODELVIEW);
            RenderSystem.popMatrix();
        }
        return new int[][] {read(under), read(over)};
    }

    private static int[] read(RenderTarget target) {
        int width = target.width;
        int height = target.height;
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

    // --- items, which Horizon draws ---

    private static GuiOps items;
    private static int count;
    private static int last;
    private static boolean drawing;

    /** Where the card's matrix puts a screen's corner now, and its scale. */
    private static Matrix3x2f pose() {
        float[] m = new float[16];
        GL11.glGetFloatv(GL11.GL_MODELVIEW_MATRIX, m);
        return new Matrix3x2f(m[0], 0, 0, m[5], m[12], m[13]);
    }

    /** Has the game's screens hand their items over: one stands in for the client's own item drawing, which draws the rest as ever. */
    static void takeItems(Minecraft minecraft) throws ReflectiveOperationException {
        ItemRenderer real = minecraft.getItemRenderer();
        Items stand = Allocate.instance(Items.class);
        for (Field field : ItemRenderer.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                field.setAccessible(true);
                field.set(stand, field.get(real));
            }
        }
        for (Field field : Minecraft.class.getDeclaredFields()) {
            if (field.getType() == ItemRenderer.class) {
                field.setAccessible(true);
                field.set(minecraft, stand);
            }
        }
    }

    private static final class Items extends ItemRenderer {
        private Items() {
            super(null, null, null);
        }

        @Override
        protected void renderGuiItem(ItemStack stack, int x, int y, BakedModel model) {
            if (!drawing) {
                super.renderGuiItem(stack, x, y, model);
                return;
            }
            items.item(stack, x, y);
            if (++count == last) {
                over.bindWrite(true);
            }
        }

        @Override
        public void renderGuiItemDecorations(Font font, ItemStack stack, int x, int y, String text) {
            String shown = text != null ? text : stack.getCount() == 1 ? null : String.valueOf(stack.getCount());
            if (!drawing) {
                super.renderGuiItemDecorations(font, stack, x, y, text);
            } else if (!stack.isEmpty() && shown != null) {
                JsonObject line = new JsonObject();
                line.addProperty("text", shown);
                items.text(line, x + 17 - font.width(shown), y + 9, 0xFFFFFFFF, true);
            }
        }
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
