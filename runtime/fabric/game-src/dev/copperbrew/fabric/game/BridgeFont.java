package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.StringSplitter;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Style;

/**
 * The font the mods' screens measure text with. Horizon draws the text, with Minecraft's default
 * font; this measures it the same way, from the same glyph sheets in Minecraft's jar: each
 * glyph's advance is its rightmost lit column plus one, as Minecraft's bitmap font provider
 * works it out, and the space font's fixed advances come first.
 */
final class BridgeFont {
    private static final float MISSING = 6;

    private final Map<Integer, Float> advances = new HashMap<>();
    /** Where each character's picture is: its file, its corners there (0 to 1), and its place on a line. */
    private final Map<Integer, Place> places = new HashMap<>();
    private static BridgeFont inWorld;

    record Place(String texture, float u0, float v0, float u1, float v1, float up, float width, float height) {
    }

    interface Drawn {
        void glyph(Place place, float x, float y, int color);
    }

    /** Text drawn in the world (a sign's), a character at a time from (x, y); a style's own colour comes before {@code color}. */
    static synchronized void draw(net.minecraft.util.FormattedCharSequence text, float x, float y, int color, Drawn out) {
        if (inWorld == null) {
            inWorld = new BridgeFont();
            try {
                inWorld.load("minecraft", "default");
            } catch (IOException e) {
                System.err.println("Copperbrew: no text in the world: " + e);
            }
        }
        float[] at = {x};
        text.accept((index, style, codepoint) -> {
            Place place = inWorld.places.get(codepoint);
            if (place != null) {
                out.glyph(place, at[0], y, style.getColor() == null ? color : style.getColor().getValue() | color & 0xFF000000);
            }
            at[0] += inWorld.width(codepoint, style);
            return true;
        });
    }

    private BridgeFont() {
    }

    /** A {@link Font} that measures with Minecraft's default font; it cannot draw on its own. */
    static Font create() throws ReflectiveOperationException, IOException {
        BridgeFont widths = new BridgeFont();
        widths.load("minecraft", "default");
        Font font = Allocate.instance(Font.class);
        set(font, "lineHeight", 9);
        set(font, "random", net.minecraft.util.RandomSource.create());
        set(font, "splitter", new StringSplitter(widths::width));
        set(font, "provider", new Glyphs(widths));
        return font;
    }

    /** Glyphs that only measure, for code that asks them their width itself. */
    private record Glyphs(BridgeFont widths) implements Font.Provider, net.minecraft.client.gui.GlyphSource {
        @Override
        public net.minecraft.client.gui.GlyphSource glyphs(net.minecraft.network.chat.FontDescription font) {
            return this;
        }

        @Override
        public net.minecraft.client.gui.font.glyphs.EffectGlyph effect() {
            return (x0, y0, x1, y1, depth, color, shadow, offset) -> null;
        }

        @Override
        public net.minecraft.client.gui.font.glyphs.BakedGlyph getGlyph(int codepoint) {
            return new net.minecraft.client.gui.font.glyphs.BakedGlyph() {
                @Override
                public com.mojang.blaze3d.font.GlyphInfo info() {
                    return com.mojang.blaze3d.font.GlyphInfo.simple(widths.advances.getOrDefault(codepoint, MISSING));
                }

                @Override
                public net.minecraft.client.gui.font.TextRenderable.Styled createGlyph(float x, float y, int color, int shadow,
                        Style style, float bold, float offset) {
                    return null;
                }
            };
        }

        @Override
        public net.minecraft.client.gui.font.glyphs.BakedGlyph getRandomGlyph(net.minecraft.util.RandomSource random, int width) {
            return getGlyph('x');
        }
    }

    private static void set(Font font, String name, Object value) throws ReflectiveOperationException {
        Field f = Font.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(font, value);
    }

    private float width(int codepoint, Style style) {
        float advance = advances.getOrDefault(codepoint, MISSING);
        return style.isBold() && advance > 0 ? advance + 1 : advance;
    }

    private void load(String namespace, String name) throws IOException {
        JsonObject font = json("assets/" + namespace + "/font/" + name + ".json");
        if (font == null) {
            return;
        }
        for (JsonElement e : font.getAsJsonArray("providers")) {
            JsonObject provider = e.getAsJsonObject();
            switch (provider.get("type").getAsString()) {
                case "reference" -> {
                    String[] id = provider.get("id").getAsString().split(":", 2);
                    load(id.length == 2 ? id[0] : "minecraft", id.length == 2 ? id[1] : id[0]);
                }
                case "space" -> {
                    for (Map.Entry<String, JsonElement> advance : provider.getAsJsonObject("advances").entrySet()) {
                        advances.putIfAbsent(advance.getKey().codePointAt(0), advance.getValue().getAsFloat());
                    }
                }
                case "bitmap" -> bitmap(provider);
                default -> {
                }
            }
        }
    }

    private void bitmap(JsonObject provider) throws IOException {
        String[] file = provider.get("file").getAsString().split(":", 2);
        String path = "assets/" + (file.length == 2 ? file[0] : "minecraft") + "/textures/" + (file.length == 2 ? file[1] : file[0]);
        BufferedImage image;
        try (InputStream in = resource(path)) {
            if (in == null) {
                return;
            }
            image = javax.imageio.ImageIO.read(in);
        }
        JsonArray rows = provider.getAsJsonArray("chars");
        int[][] codepoints = new int[rows.size()][];
        for (int r = 0; r < rows.size(); r++) {
            codepoints[r] = rows.get(r).getAsString().codePoints().toArray();
        }
        int cellW = image.getWidth() / codepoints[0].length;
        int cellH = image.getHeight() / codepoints.length;
        int height = provider.has("height") ? provider.get("height").getAsInt() : 8;
        float scale = (float) height / cellH;
        for (int r = 0; r < codepoints.length; r++) {
            for (int c = 0; c < codepoints[r].length; c++) {
                int codepoint = codepoints[r][c];
                if (codepoint == 0 || advances.containsKey(codepoint)) {
                    continue;
                }
                int lit = litWidth(image, c * cellW, r * cellH, cellW, cellH);
                if (lit > 0) {
                    places.put(codepoint, new Place((file.length == 2 ? file[0] + ":" + file[1] : file[0]).replace("minecraft:", "").replace(".png", ""),
                            (float) c / codepoints[0].length, (float) r / codepoints.length, (float) (c + 1) / codepoints[0].length,
                            (float) (r + 1) / codepoints.length, 7 - provider.get("ascent").getAsInt(), cellW * scale, height));
                }
                advances.put(codepoint, (float) ((int) (0.5 + lit * scale) + 1));
            }
        }
    }

    private static int litWidth(BufferedImage image, int x0, int y0, int w, int h) {
        for (int x = w - 1; x >= 0; x--) {
            for (int y = 0; y < h; y++) {
                if ((image.getRGB(x0 + x, y0 + y) >>> 24) != 0) {
                    return x + 1;
                }
            }
        }
        return 0;
    }

    private static JsonObject json(String path) throws IOException {
        try (InputStream in = resource(path)) {
            return in == null ? null : JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static InputStream resource(String path) {
        return BridgeFont.class.getClassLoader().getResourceAsStream(path);
    }
}
