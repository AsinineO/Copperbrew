package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;

/**
 * What any renderer of Minecraft 1.21.1 or a mod draws, as faces Horizon can draw: it is given this
 * in place of Minecraft's buffers. A face's texture is a whole texture file, or, for one stitched
 * into an atlas, the sprite its middle lies in; its texture coordinates run from 0 to 1 over that.
 */
final class OldDraw implements MultiBufferSource {
    /** Four corners ({@code x, y, z} each) with their texture coordinates; the colour is ARGB. */
    record Quad(String sprite, float[] at, float[] uv, int color, boolean twoSided) {
    }

    private record Kind(ResourceLocation texture, boolean twoSided, int corners) {
    }

    private static final Map<RenderType, Kind> KINDS = new IdentityHashMap<>();
    private static final Map<TextureAtlas, Map<Long, TextureAtlasSprite>> GRIDS = new IdentityHashMap<>();
    private static final int CELL = 8;

    private final Map<RenderType, Vertices> open = new IdentityHashMap<>();
    private final List<Quad> quads = new ArrayList<>();

    @Override
    public VertexConsumer getBuffer(RenderType type) {
        return open.computeIfAbsent(type, t -> new Vertices(kind(t)));
    }

    List<Quad> quads() {
        open.values().forEach(Vertices::close);
        return quads;
    }

    /** The texture and drawing mode of a render type; both are private to it. */
    private static synchronized Kind kind(RenderType type) {
        return KINDS.computeIfAbsent(type, t -> {
            ResourceLocation texture = null;
            boolean twoSided = false;
            try {
                Object state = find(t, "state");
                if (state != null) {
                    var read = Class.forName("net.minecraft.client.renderer.RenderStateShard$EmptyTextureStateShard")
                            .getDeclaredMethod("cutoutTexture");
                    read.setAccessible(true);
                    texture = (ResourceLocation) ((Optional<?>) read.invoke(find(state, "textureState"))).orElse(null);
                    twoSided = find(state, "cullState").equals(find(RenderType.class, null, "NO_CULL"));
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                System.err.println("Copperbrew: no texture read from " + t + ": " + e);
            }
            VertexFormat.Mode mode = t.mode();
            return new Kind(texture, twoSided, mode == VertexFormat.Mode.QUADS ? 4 : mode == VertexFormat.Mode.TRIANGLES ? 3 : 0);
        });
    }

    private static Object find(Object of, String name) throws ReflectiveOperationException {
        return find(of.getClass(), of, name);
    }

    static Object find(Class<?> from, Object of, String name) throws ReflectiveOperationException {
        for (Class<?> c = from; c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getName().equals(name)) {
                    f.setAccessible(true);
                    return f.get(of);
                }
            }
        }
        return null;
    }

    private static TextureAtlasSprite spriteAt(TextureAtlas atlas, float u, float v) {
        try {
            int width = (int) find(atlas, "width");
            int height = (int) find(atlas, "height");
            var stitched = (Map<?, ?>) find(atlas, "texturesByName");
            Map<Long, TextureAtlasSprite> grid;
            synchronized (GRIDS) {
                grid = GRIDS.computeIfAbsent(atlas, a -> {
                    Map<Long, TextureAtlasSprite> made = new java.util.HashMap<>();
                    for (Object each : stitched.values()) {
                        var sprite = (TextureAtlasSprite) each;
                        for (int x = 0; x < sprite.contents().width(); x += CELL) {
                            for (int y = 0; y < sprite.contents().height(); y += CELL) {
                                made.put(cell(sprite.getX() + x, sprite.getY() + y), sprite);
                            }
                        }
                    }
                    return made;
                });
            }
            return grid.get(cell((int) (u * width), (int) (v * height)));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long cell(int x, int y) {
        return (long) (x / CELL) << 32 | y / CELL;
    }

    /** A texture as Horizon names a sprite ({@code mymod:entity/golem}). */
    static String sprite(ResourceLocation texture) {
        String path = texture.getPath();
        path = path.startsWith("textures/") ? path.substring("textures/".length()) : path;
        path = path.endsWith(".png") ? path.substring(0, path.length() - 4) : path;
        return "minecraft".equals(texture.getNamespace()) ? path : texture.getNamespace() + ":" + path;
    }

    private final class Vertices implements VertexConsumer {
        private final Kind kind;
        private final float[] at = new float[12];
        private final float[] uv = new float[8];
        private int color;
        private int corner = -1;

        Vertices(Kind kind) {
            this.kind = kind;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            if (kind.corners == 0) {
                return this; // lines and strips
            }
            if (corner == kind.corners - 1) {
                close();
            }
            corner++;
            at[corner * 3] = x;
            at[corner * 3 + 1] = y;
            at[corner * 3 + 2] = z;
            if (corner == 0) {
                color = -1;
            }
            return this;
        }

        @Override
        public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            if (corner == 0) {
                color = (alpha & 255) << 24 | (red & 255) << 16 | (green & 255) << 8 | blue & 255;
            }
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            if (corner >= 0) {
                uv[corner * 2] = u;
                uv[corner * 2 + 1] = v;
            }
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this;
        }

        /** The last vertex has no end of its own: its face is done when the next begins, or at the very end. */
        void close() {
            if (corner != kind.corners - 1 || corner < 0 || kind.texture == null || (color >>> 24) == 0) {
                corner = -1;
                return;
            }
            corner = -1;
            if (kind.corners == 3) { // a triangle is a face with its last corner twice
                System.arraycopy(at, 6, at, 9, 3);
                System.arraycopy(uv, 4, uv, 6, 2);
            }
            float[] own = uv.clone();
            String name = sprite(kind.texture);
            if (Minecraft.getInstance().getTextureManager().getTexture(kind.texture, null) instanceof TextureAtlas atlas) {
                TextureAtlasSprite sprite = spriteAt(atlas, (uv[0] + uv[2] + uv[4] + uv[6]) / 4, (uv[1] + uv[3] + uv[5] + uv[7]) / 4);
                if (sprite == null) {
                    return;
                }
                within(sprite, own);
                name = sprite(sprite.contents().name());
            }
            quads.add(new Quad(name, at.clone(), own, color, kind.twoSided));
        }
    }

    private static void within(TextureAtlasSprite sprite, float[] uv) {
        for (int i = 0; i < 8; i += 2) {
            uv[i] = (uv[i] - sprite.getU0()) / (sprite.getU1() - sprite.getU0());
            uv[i + 1] = (uv[i + 1] - sprite.getV0()) / (sprite.getV1() - sprite.getV0());
        }
    }

    /** A baked model's face, in the numbers a block's vertices are packed in. */
    static Quad of(BakedQuad quad) {
        int[] packed = quad.getVertices();
        int stride = packed.length / 4;
        float[] at = new float[12];
        float[] uv = new float[8];
        for (int i = 0; i < 4; i++) {
            for (int k = 0; k < 3; k++) {
                at[i * 3 + k] = Float.intBitsToFloat(packed[i * stride + k]);
            }
            uv[i * 2] = Float.intBitsToFloat(packed[i * stride + 4]);
            uv[i * 2 + 1] = Float.intBitsToFloat(packed[i * stride + 5]);
        }
        within(quad.getSprite(), uv);
        return new Quad(sprite(quad.getSprite().contents().name()), at, uv, -1, false);
    }

    /** The faces as the ops Horizon draws a block entity by. */
    JsonArray ops() {
        JsonArray ops = new JsonArray();
        for (Quad quad : quads()) {
            float u0 = Float.MAX_VALUE, u1 = -Float.MAX_VALUE, v0 = Float.MAX_VALUE, v1 = -Float.MAX_VALUE;
            for (int i = 0; i < 8; i += 2) {
                u0 = Math.min(u0, quad.uv[i]);
                u1 = Math.max(u1, quad.uv[i]);
                v0 = Math.min(v0, quad.uv[i + 1]);
                v1 = Math.max(v1, quad.uv[i + 1]);
            }
            int start = 0; // the corner with the texture's top left comes first
            float best = Float.MAX_VALUE;
            for (int i = 0; i < 4; i++) {
                float du = quad.uv[i * 2] - u0;
                float dv = quad.uv[i * 2 + 1] - v0;
                if (du * du + dv * dv < best) {
                    best = du * du + dv * dv;
                    start = i;
                }
            }
            JsonObject op = new JsonObject();
            op.addProperty("t", "quad");
            op.addProperty("sprite", quad.sprite);
            op.add("c", corners(quad.at, start, 1));
            if (quad.twoSided) {
                op.add("back", corners(quad.at, start, 3));
            }
            JsonArray uv = new JsonArray();
            for (float edge : new float[] {u0, v0, u1, v1}) {
                uv.add(edge * 16);
            }
            op.add("uv", uv);
            JsonArray each = new JsonArray();
            for (float f : quad.uv) {
                each.add(f * 16);
            }
            op.add("uvs", each);
            op.addProperty("tint", quad.color & 0xFFFFFF);
            op.addProperty("alpha", quad.color >>> 24);
            ops.add(op);
        }
        return ops;
    }

    private static JsonArray corners(float[] at, int start, int step) {
        JsonArray out = new JsonArray();
        for (int k = 0; k < 4; k++) {
            int corner = (start + k * step) % 4;
            for (int i = 0; i < 3; i++) {
                out.add(at[corner * 3 + i]);
            }
        }
        return out;
    }
}
