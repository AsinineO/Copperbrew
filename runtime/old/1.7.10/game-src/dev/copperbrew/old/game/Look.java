package dev.copperbrew.old.game;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderBlocks;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraftforge.client.ForgeHooksClient;

/** What a block looks like: this game has no models, but code that writes each block's faces to the {@code Tessellator}, where they are read. */
final class Look {
    private Look() {
    }

    /** A face: each corner x, y, z in the block and u, v in the sprite; its colour without the shade of its side. */
    record Face(float[] corners, TextureAtlasSprite sprite, int argb) {
        /** The side of the block's cube it lies on (this game's number), or -1. */
        int side() {
            for (int side = 0; side < 6; side++) {
                int axis = side < 2 ? 1 : side < 4 ? 2 : 0;
                float at = side & 1;
                boolean on = true;
                for (int i = 0; i < 4; i++) {
                    on &= Math.abs(corners[i * 5 + axis] - at) < 1e-3f;
                }
                if (on) {
                    return side;
                }
            }
            return -1;
        }
    }

    static List<Face> block(RenderBlocks renderer, Block block, int x, int y, int z) {
        List<Face> out = new ArrayList<>();
        Tessellator to = Tessellator.instance;
        Minecraft.getMinecraft().gameSettings.ambientOcclusion = 0; // Horizon lights it
        Minecraft.getMinecraft().renderEngine.bindTexture(TextureMap.locationBlocksTexture);
        try {
            for (int pass = 0; pass < 2; pass++) {
                if (block.canRenderInPass(pass)) {
                    ForgeHooksClient.setRenderPass(pass);
                    to.startDrawingQuads();
                    to.setTranslation(-x, -y, -z);
                    renderer.renderBlockByRenderType(block, x, y, z);
                    if (to.isDrawing && to.drawMode == 7) {
                        read(to, out);
                    }
                    reset();
                }
            }
        } finally {
            ForgeHooksClient.setRenderPass(-1);
            reset();
        }
        return out;
    }

    /** What was begun is dropped: after a fault the next one would find it still open. */
    static void reset() {
        Tessellator to = Tessellator.instance;
        to.isDrawing = false;
        to.reset();
        to.setTranslation(0, 0, 0);
    }

    private static void read(Tessellator from, List<Face> out) {
        int[] raw = from.rawBuffer;
        for (int first = 0; first + 4 <= from.vertexCount; first += 4) {
            float[] c = new float[20];
            float u = 0;
            float v = 0;
            int red = 0;
            int green = 0;
            int blue = 0;
            for (int i = 0; i < 4; i++) {
                int at = (first + i) * 8;
                for (int j = 0; j < 5; j++) {
                    c[i * 5 + j] = Float.intBitsToFloat(raw[at + j]);
                }
                u += c[i * 5 + 3] / 4;
                v += c[i * 5 + 4] / 4;
                int abgr = from.hasColor ? raw[at + 5] : -1;
                red = Math.max(red, abgr & 255);
                green = Math.max(green, abgr >> 8 & 255);
                blue = Math.max(blue, abgr >> 16 & 255);
            }
            TextureAtlasSprite sprite = Pictures.sprite(false, u, v);
            for (int i = 0; i < 4; i++) {
                c[i * 5 + 3] = (c[i * 5 + 3] - sprite.getMinU()) / (sprite.getMaxU() - sprite.getMinU());
                c[i * 5 + 4] = (c[i * 5 + 4] - sprite.getMinV()) / (sprite.getMaxV() - sprite.getMinV());
            }
            float shade = shade(c);
            if (Math.max(red, Math.max(green, blue)) <= shade * 255 + 1) {
                red = Math.min(255, Math.round(red / shade));
                green = Math.min(255, Math.round(green / shade));
                blue = Math.min(255, Math.round(blue / shade));
            }
            if (Math.min(red, Math.min(green, blue)) >= 253) {
                red = green = blue = 255; // white, rounded twice
            }
            out.add(new Face(c, sprite, 0xFF000000 | red << 16 | green << 8 | blue));
        }
    }

    /** How dark this game draws a side that faces this way; Horizon does so itself. */
    static float shade(float[] c) {
        float[] a = new float[3];
        float[] b = new float[3];
        for (int i = 0; i < 3; i++) {
            a[i] = c[10 + i] - c[i];
            b[i] = c[15 + i] - c[5 + i];
        }
        float x = a[1] * b[2] - a[2] * b[1];
        float y = a[2] * b[0] - a[0] * b[2];
        float z = a[0] * b[1] - a[1] * b[0];
        float most = 0.99f * (float) Math.sqrt(x * x + y * y + z * z);
        return Math.abs(x) > most ? 0.6f : Math.abs(z) > most ? 0.8f : y < -most ? 0.5f : 1;
    }

    /** A self-check: a face looking down, one looking north, one aslant. */
    static void check() {
        if (shade(new float[] {0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 1, 0, 0}) != 0.5f
                || shade(new float[] {0, 1, 0, 0, 0, 1, 1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0}) != 0.8f
                || shade(new float[] {0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 1, 1, 1, 0, 0, 1, 0, 1, 0, 0}) != 1) {
            throw new AssertionError("the shades of a block's sides");
        }
    }
}
