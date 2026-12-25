package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.RenderItem;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms.TransformType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/** What the mods' screens and renderers draw, as the ops Horizon replays: {@link Gl} says what was drawn, this names its pictures. */
final class Drawing {
    private Drawing() {
    }

    // --- the parts of the game that draw text and items are told apart from other faces ---

    private record Text(String text, float x, float y, int colour, boolean shadow, float[] pose) {
    }

    private record Item(ItemStack stack, TransformType display, float[] pose) {
    }

    record Tip(List<String> lines, int x, int y) {
    }

    private static final FloatBuffer MATRIX = BufferUtils.createFloatBuffer(16);

    /** The current place and size: by columns, as OpenGL keeps it. */
    private static float[] pose() {
        MATRIX.clear();
        GL11.glGetFloat(GL11.GL_MODELVIEW_MATRIX, MATRIX);
        float[] out = new float[16];
        MATRIX.get(out);
        return out;
    }

    /** Whether a screen or the overlay is being recorded, not something in the world. */
    private static boolean flat;

    private static final class Font extends FontRenderer {
        Font(Minecraft minecraft, ResourceLocation letters) {
            super(minecraft.gameSettings, letters, minecraft.renderEngine, false);
        }

        @Override
        public int drawString(String text, float x, float y, int colour, boolean shadow) {
            if (!Gl.recording() || text == null) {
                return super.drawString(text, x, y, colour, shadow);
            }
            if (flat && !text.isEmpty()) { // shortcut: text on signs and the like in the world is left out, until Horizon's world drawing takes text
                Gl.mark(new Text(text, x, y, (colour & 0xFC000000) == 0 ? colour | 0xFF000000 : colour, shadow, pose()));
            }
            return (int) x + getStringWidth(text) + (shadow ? 1 : 0);
        }
    }

    /** Made without its constructor, which would set up every item's model again. */
    private static class Items extends RenderItem {
        Items() {
            super(null, null, null);
        }

        @Override
        public void renderItemAndEffectIntoGUI(EntityLivingBase holder, ItemStack stack, int x, int y) {
            put(stack, x, y);
        }

        @Override
        public void renderItemIntoGUI(ItemStack stack, int x, int y) {
            put(stack, x, y);
        }

        private static void put(ItemStack stack, int x, int y) {
            if (!stack.isEmpty() && Gl.recording()) {
                float[] at = pose();
                for (int i = 0; i < 3; i++) {
                    at[12 + i] += at[i] * x + at[4 + i] * y;
                }
                Gl.mark(new Item(stack.copy(), null, at));
            }
        }

        @Override
        public void renderItem(ItemStack stack, TransformType display) {
            if (!Gl.recording()) {
                super.renderItem(stack, display);
            } else if (!stack.isEmpty() && !flat) {
                Gl.mark(new Item(stack.copy(), display, pose()));
            }
        }
    }

    static void install(Minecraft minecraft) throws ReflectiveOperationException {
        for (String field : new String[] {"fontRenderer", "standardGalacticFontRenderer"}) {
            boolean usual = field.equals("fontRenderer");
            Font font = new Font(minecraft, new ResourceLocation(usual ? "textures/font/ascii.png" : "textures/font/ascii_sga.png"));
            font.onResourceManagerReload(minecraft.getResourceManager());
            if (usual) {
                minecraft.fontRenderer = font;
                minecraft.renderManager.textRenderer = font;
            }
        }
        Field unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafe.setAccessible(true);
        Items items = (Items) ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(Items.class);
        for (Field f : RenderItem.class.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) {
                f.setAccessible(true);
                f.set(items, f.get(minecraft.renderItem));
            }
        }
        minecraft.renderItem = items;
    }

    // --- pictures ---

    private static final Map<Integer, ResourceLocation> TEXTURES = new HashMap<>();
    private static final Map<Integer, int[]> SIZES = new HashMap<>();
    private static TextureAtlasSprite[] cells;
    private static int across;
    private static int down;
    private static final int CELL = 8;

    /** Which picture has this number for OpenGL; null for one made by code. */
    private static ResourceLocation texture(int id) {
        ResourceLocation known = TEXTURES.get(id);
        if (known == null && !TEXTURES.containsKey(id)) {
            Minecraft.getMinecraft().renderEngine.mapTextureObjects.forEach((name, texture) -> TEXTURES.put(texture.getGlTextureId(), name));
            known = TEXTURES.get(id);
            if (known == null && id != 0) {
                TEXTURES.put(id, null); // shortcut: a picture made by code (a map, a skin) is not shown, until it is sent along
            }
        }
        return known;
    }

    private static int[] size(int id) {
        return SIZES.computeIfAbsent(id, k -> {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
            return new int[] {Math.max(1, GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH)),
                Math.max(1, GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT))};
        });
    }

    /** A face's sprite; one whose maker left it out is found by where the face's corners are in the atlas. */
    static TextureAtlasSprite sprite(net.minecraft.client.renderer.block.model.BakedQuad quad) {
        if (quad.getSprite() != null) {
            return quad.getSprite();
        }
        int size = quad.getFormat().getIntegerSize();
        int at = quad.getFormat().getUvOffsetById(0) / 4;
        float u = 0;
        float v = 0;
        for (int i = 0; i < 4; i++) {
            u += Float.intBitsToFloat(quad.getVertexData()[i * size + at]) / 4;
            v += Float.intBitsToFloat(quad.getVertexData()[i * size + at + 1]) / 4;
        }
        var all = Minecraft.getMinecraft().getTextureMapBlocks();
        TextureAtlasSprite found = sprite(u, v);
        return found == null ? all.getMissingSprite() : found;
    }

    /** The sprite of the blocks' atlas at a point of it. */
    private static TextureAtlasSprite sprite(float u, float v) {
        TextureAtlasSprite any = Minecraft.getMinecraft().getTextureMapBlocks().getMissingSprite();
        int[] size = {Math.round(any.getIconWidth() / (any.getMaxU() - any.getMinU())), Math.round(any.getIconHeight() / (any.getMaxV() - any.getMinV()))};
        if (cells == null) {
            across = size[0] / CELL + 1;
            down = size[1] / CELL + 1;
            cells = new TextureAtlasSprite[across * down];
            for (TextureAtlasSprite sprite : Minecraft.getMinecraft().getTextureMapBlocks().mapUploadedSprites.values()) {
                for (int y = sprite.getOriginY() / CELL; y * CELL < sprite.getOriginY() + sprite.getIconHeight() && y < down; y++) {
                    for (int x = sprite.getOriginX() / CELL; x * CELL < sprite.getOriginX() + sprite.getIconWidth() && x < across; x++) {
                        cells[y * across + x] = sprite;
                    }
                }
            }
        }
        int x = (int) (u * size[0]) / CELL;
        int y = (int) (v * size[1]) / CELL;
        return x < 0 || y < 0 || x >= across || y >= down ? null : cells[y * across + x];
    }

    /** A texture's name as Horizon has it: this game's own Minecraft pictures are kept apart from 26.3's. */
    private static String named(ResourceLocation texture) {
        String path = texture.getPath();
        path = path.startsWith("textures/") ? path.substring("textures/".length()) : path;
        path = path.endsWith(".png") ? path.substring(0, path.length() - 4) : path;
        return Names.vanilla(texture) ? Export.namespace() + ":copperbrew/1.12.2/minecraft/" + path : texture.getNamespace() + ":" + path;
    }

    static final String WHITE = "block/copperbrew/1.12.2/white";

    private static int argb(float[] v, int corner) {
        int out = 0;
        for (int i : new int[] {6, 3, 4, 5}) {
            out = out << 8 | Math.max(0, Math.min(255, Math.round(v[corner * Gl.SIZE + i] * 255)));
        }
        return out;
    }

    /** The faces' picture and its corners' places in it, 0 to 1; what is not a picture of its own is white. */
    private static final class Picture {
        String name;
        TextureAtlasSprite sprite;
        final float[] uv = new float[32];

        boolean read(int count, float[] v, int texture) {
            ResourceLocation from = texture == 0 ? null : texture(texture);
            sprite = null;
            if (texture == 0) {
                name = Export.namespace() + ":" + WHITE;
                Arrays.fill(uv, 0.5f);
                return true;
            }
            if (from == null) {
                return false;
            }
            float u = 0;
            float w = 0;
            for (int i = 0; i < count; i++) {
                float q = v[i * Gl.SIZE + 10] == 0 ? 1 : v[i * Gl.SIZE + 10];
                u += uv[i * 2] = v[i * Gl.SIZE + 7] / q;
                w += uv[i * 2 + 1] = v[i * Gl.SIZE + 8] / q;
            }
            if (!from.equals(TextureMap.LOCATION_BLOCKS_TEXTURE)) {
                name = named(from);
                return true;
            }
            sprite = sprite(u / count, w / count);
            if (sprite == null) {
                return false;
            }
            name = Models.name(sprite, "block");
            for (int i = 0; i < count; i++) {
                uv[i * 2] = (uv[i * 2] - sprite.getMinU()) / (sprite.getMaxU() - sprite.getMinU());
                uv[i * 2 + 1] = (uv[i * 2 + 1] - sprite.getMinV()) / (sprite.getMaxV() - sprite.getMinV());
            }
            return true;
        }
    }

    // --- in the world ---

    /** Half the width of the room a thing in the world is drawn in, in blocks, and the window it is told in. */
    private static final int ROOM = 64;
    private static final int WINDOW = 8192;

    /** What {@code draw} draws around the point it takes as 0, 0, 0, in ops for Horizon's world. */
    static JsonArray world(Runnable draw) {
        JsonArray ops = new JsonArray();
        Faces faces = new Faces(ops);
        begin(WINDOW, WINDOW, () -> GL11.glOrtho(-ROOM, ROOM, -ROOM, ROOM, -ROOM, ROOM));
        try {
            flat = false;
            Gl.record(draw, new Gl.Sink() {
                private final Picture picture = new Picture();

                @Override
                public void mark(Object mark) {
                    if (mark instanceof Item) {
                        faces.flush();
                        ops.add(item((Item) mark));
                    }
                }

                @Override
                public void face(int count, float[] v, int texture, boolean culled) {
                    if (count > 12 || !picture.read(count, v, texture)) {
                        return;
                    }
                    float[] corners = new float[count * 5];
                    for (int i = 0; i < count; i++) {
                        corners[i * 5] = v[i * Gl.SIZE] * 2 * ROOM / WINDOW - ROOM;
                        corners[i * 5 + 1] = v[i * Gl.SIZE + 1] * 2 * ROOM / WINDOW - ROOM;
                        corners[i * 5 + 2] = -(2 * v[i * Gl.SIZE + 2] - 1) * ROOM;
                        corners[i * 5 + 3] = picture.uv[i * 2];
                        corners[i * 5 + 4] = picture.uv[i * 2 + 1];
                    }
                    faces.add(picture.name, count, corners, argb(v, 0), !culled);
                }
            });
        } finally {
            faces.flush();
            end();
        }
        return ops;
    }

    private static JsonObject item(Item item) {
        JsonObject op = new JsonObject();
        op.addProperty("t", "item");
        op.addProperty("item", Names.shown(item.stack));
        op.addProperty("count", item.stack.getCount());
        op.addProperty("nbt", Names.write(item.stack).toString());
        op.addProperty("display", item.display == null ? "fixed" : Models.place(item.display));
        float[] m = item.pose;
        float[] scale = new float[3];
        for (int i = 0; i < 3; i++) {
            scale[i] = (float) Math.sqrt(m[i * 4] * m[i * 4] + m[i * 4 + 1] * m[i * 4 + 1] + m[i * 4 + 2] * m[i * 4 + 2]);
        }
        op.add("translate", Bridge.array(m[12], m[13], m[14]));
        op.add("rotate", turn(m, scale));
        op.add("scale", Bridge.array(scale[0], scale[1], scale[2]));
        return op;
    }

    /** The turn in a matrix as an axis and degrees; a mirrored one's mirror goes into the x scale. */
    static JsonArray turn(float[] m, float[] scale) {
        if (scale[0] < 1e-6f || scale[1] < 1e-6f || scale[2] < 1e-6f) {
            return Bridge.array(0, 0, 1, 0);
        }
        float mirrored = m[0] * (m[5] * m[10] - m[6] * m[9]) - m[4] * (m[1] * m[10] - m[2] * m[9]) + m[8] * (m[1] * m[6] - m[2] * m[5]);
        scale[0] = mirrored < 0 ? -scale[0] : scale[0];
        double[][] r = new double[3][3]; // by row and column
        for (int c = 0; c < 3; c++) {
            for (int i = 0; i < 3; i++) {
                r[i][c] = m[c * 4 + i] / scale[c];
            }
        }
        double angle = Math.acos(Math.max(-1, Math.min(1, (r[0][0] + r[1][1] + r[2][2] - 1) / 2)));
        double x = r[2][1] - r[1][2];
        double y = r[0][2] - r[2][0];
        double z = r[1][0] - r[0][1];
        if (Math.PI - angle < 1e-3) { // half a turn: the axis is in what is left of the diagonal
            x = Math.sqrt(Math.max(0, (r[0][0] + 1) / 2));
            y = Math.copySign(Math.sqrt(Math.max(0, (r[1][1] + 1) / 2)), x > 1e-3 ? r[0][1] : 1);
            z = Math.copySign(Math.sqrt(Math.max(0, (r[2][2] + 1) / 2)), x > 1e-3 ? r[0][2] : r[1][2]);
        }
        double length = Math.sqrt(x * x + y * y + z * z);
        return length < 1e-6 ? Bridge.array(0, 0, 1, 0) : Bridge.array(x / length, y / length, z / length, Math.toDegrees(angle));
    }

    // --- on the screen ---

    /** What {@code draw} draws on a screen of this size, in ops for Horizon's. */
    static JsonArray screen(int width, int height, Runnable draw) {
        JsonArray ops = new JsonArray();
        JsonObject[] tip = new JsonObject[1];
        begin(width, height, () -> GL11.glOrtho(0, width, height, 0, 1000, 3000));
        GL11.glTranslatef(0, 0, -2000);
        try {
            flat = true;
            Gl.record(draw, new Gl.Sink() {
                private final Picture picture = new Picture();
                private float[] triangle;
                private int of;
                private boolean clipped;

                @Override
                public void mark(Object mark) {
                    triangle = null;
                    if (mark instanceof Text) {
                        text(ops, (Text) mark);
                    } else if (mark instanceof Item item) {
                        JsonObject op = new JsonObject();
                        op.addProperty("o", "item");
                        op.addProperty("id", Names.shown(item.stack));
                        op.addProperty("count", item.stack.getCount());
                        if (item.stack.hasTagCompound() || item.stack.isItemDamaged()) {
                            op.addProperty("stack", Names.write(item.stack).toString());
                        }
                        placed(op, item.pose, 0, 0, "at");
                        ops.add(op);
                    } else if (mark instanceof Tip) {
                        JsonObject op = new JsonObject();
                        op.addProperty("o", "tip");
                        JsonArray lines = new JsonArray();
                        ((Tip) mark).lines.forEach(line -> lines.add(text(line)));
                        op.add("lines", lines);
                        op.add("at", Bridge.array(((Tip) mark).x, ((Tip) mark).y));
                        tip[0] = op;
                    } else if (mark instanceof int[] r) {
                        clip(new float[] {r[0], height - r[1] - r[3], r[0] + r[2], height - r[1]});
                    } else if (mark instanceof Boolean) {
                        clip(null);
                    }
                }

                private void clip(float[] to) {
                    if (clipped) {
                        op(ops, "unclip");
                    }
                    clipped = to != null;
                    if (clipped) {
                        op(ops, "clip").add("r", Bridge.array(to[0], to[1], to[2], to[3]));
                    }
                }

                @Override
                public void face(int count, float[] v, int texture, boolean culled) {
                    if (count == 3) {
                        float[] all = new float[15];
                        for (int i = 0; i < 3; i++) {
                            float q = v[i * Gl.SIZE + 10] == 0 ? 1 : v[i * Gl.SIZE + 10];
                            float[] one = {v[i * Gl.SIZE], v[i * Gl.SIZE + 1], v[i * Gl.SIZE + 2], v[i * Gl.SIZE + 7] / q, v[i * Gl.SIZE + 8] / q};
                            System.arraycopy(one, 0, all, i * 5, 5);
                        }
                        float[] joined = triangle != null && of == texture ? Faces.join(triangle, all) : null;
                        if (joined == null) {
                            triangle = all;
                            of = texture;
                            return;
                        }
                        triangle = null;
                        float[] quad = new float[4 * Gl.SIZE];
                        for (int i = 0; i < 4; i++) {
                            System.arraycopy(v, 0, quad, i * Gl.SIZE, Gl.SIZE);
                            System.arraycopy(joined, i * 5, quad, i * Gl.SIZE, 3);
                            quad[i * Gl.SIZE + 7] = joined[i * 5 + 3];
                            quad[i * Gl.SIZE + 8] = joined[i * 5 + 4];
                            quad[i * Gl.SIZE + 10] = 1;
                        }
                        v = quad;
                    } else if (count != 4) {
                        return;
                    } else {
                        triangle = null;
                    }
                    int first = -1;
                    int last = -1;
                    float x0 = Float.MAX_VALUE;
                    float y0 = Float.MAX_VALUE;
                    float x1 = -Float.MAX_VALUE;
                    float y1 = -Float.MAX_VALUE;
                    for (int i = 0; i < 4; i++) {
                        x0 = Math.min(x0, v[i * Gl.SIZE]);
                        x1 = Math.max(x1, v[i * Gl.SIZE]);
                        y0 = Math.min(y0, height - v[i * Gl.SIZE + 1]);
                        y1 = Math.max(y1, height - v[i * Gl.SIZE + 1]);
                    }
                    for (int i = 0; i < 4; i++) {
                        float x = v[i * Gl.SIZE];
                        float y = height - v[i * Gl.SIZE + 1];
                        if (Math.min(x - x0, x1 - x) > 0.05f || Math.min(y - y0, y1 - y) > 0.05f) {
                            return; // shortcut: turned faces are left out, until Horizon's screens take four corners
                        }
                        if (x - x0 < 0.05f && y - y0 < 0.05f) {
                            first = i;
                        } else if (x1 - x < 0.05f && y1 - y < 0.05f) {
                            last = i;
                        }
                    }
                    if (first < 0 || last < 0) {
                        return;
                    }
                    int top = argb(v, first);
                    int bottom = argb(v, last);
                    if (texture == 0) {
                        if ((top >>> 24) + (bottom >>> 24) != 0) {
                            JsonObject op = op(ops, top == bottom ? "fill" : "grad");
                            op.add("r", Bridge.array(tidy(x0), tidy(y0), tidy(x1), tidy(y1)));
                            op.addProperty(top == bottom ? "c" : "t", top);
                            if (top != bottom) {
                                op.addProperty("b", bottom);
                            }
                        }
                        return;
                    }
                    if (top >>> 24 == 0 || !picture.read(4, v, texture)) {
                        return;
                    }
                    int[] size = picture.sprite == null ? size(texture) : new int[] {picture.sprite.getIconWidth(), picture.sprite.getIconHeight()};
                    float u0 = picture.uv[first * 2] * size[0];
                    float v0 = picture.uv[first * 2 + 1] * size[1];
                    JsonObject op = op(ops, "blit");
                    op.addProperty("tex", picture.name);
                    op.add("r", Bridge.array(tidy(x0), tidy(y0), tidy(x1 - x0), tidy(y1 - y0)));
                    op.add("uv", Bridge.array(tidy(u0), tidy(v0)));
                    op.add("src", Bridge.array(tidy(picture.uv[last * 2] * size[0] - u0), tidy(picture.uv[last * 2 + 1] * size[1] - v0)));
                    op.add("size", Bridge.array(size[0], size[1]));
                    op.addProperty("c", top);
                }
            });
        } finally {
            end();
        }
        if (tip[0] != null) {
            ops.add(tip[0]);
        }
        return ops;
    }

    private static float tidy(float v) {
        return Math.abs(v - Math.round(v)) < 0.02f ? Math.round(v) : Math.round(v * 100) / 100f;
    }

    private static JsonObject op(JsonArray ops, String name) {
        JsonObject op = new JsonObject();
        op.addProperty("o", name);
        ops.add(op);
        return op;
    }

    /** Where a thing at x, y goes: its place on the screen, or its place and the pose it is under where that is larger or smaller. */
    private static void placed(JsonObject op, float[] pose, float x, float y, String key) {
        if (Math.abs(pose[0] - 1) < 1e-3 && Math.abs(pose[5] - 1) < 1e-3) {
            op.add(key, Bridge.array(tidy(pose[12] + x), tidy(pose[13] + y)));
        } else {
            op.add("pose", Bridge.array(pose[0], pose[5], pose[12], pose[13]));
            op.add(key, Bridge.array(tidy(x), tidy(y)));
        }
    }

    private static void text(JsonArray ops, Text text) {
        JsonObject op = op(ops, "text");
        placed(op, text.pose, text.x, text.y, "at");
        op.add("t", text(text.text));
        op.addProperty("c", text.colour);
        op.addProperty("sh", text.shadow);
    }

    private static final String[] COLOURS = {"black", "dark_blue", "dark_green", "dark_aqua", "dark_red", "dark_purple", "gold", "gray", "dark_gray", "blue",
        "green", "aqua", "red", "light_purple", "yellow", "white"};
    private static final Map<Character, String> STYLES = Map.of('k', "obfuscated", 'l', "bold", 'm', "strikethrough", 'n', "underlined", 'o', "italic");

    /** A line with this game's marks for colours and styles, as parts that say theirs. */
    static JsonObject text(String line) {
        JsonObject whole = new JsonObject();
        whole.addProperty("text", "");
        JsonArray parts = new JsonArray();
        JsonObject style = new JsonObject();
        int from = 0;
        for (int i = 0; i <= line.length(); i++) {
            boolean mark = i + 1 < line.length() && line.charAt(i) == '\u00a7';
            if (i < line.length() && !mark) {
                continue;
            }
            if (i > from) {
                JsonObject part = new JsonObject();
                part.addProperty("text", line.substring(from, i));
                style.entrySet().forEach(e -> part.add(e.getKey(), e.getValue()));
                parts.add(part);
            }
            if (mark) {
                char code = Character.toLowerCase(line.charAt(i + 1));
                int colour = "0123456789abcdef".indexOf(code);
                if (STYLES.containsKey(code)) {
                    style.add(STYLES.get(code), new JsonPrimitive(true));
                } else {
                    style = new JsonObject();
                    if (colour >= 0) {
                        style.addProperty("color", COLOURS[colour]);
                    }
                }
                from = i + 2;
                i++;
            }
        }
        if (parts.size() == 1) {
            return parts.get(0).getAsJsonObject();
        }
        if (parts.size() > 1) {
            whole.add("extra", parts);
        }
        return whole;
    }

    // --- the game's own drawing state, put back after ---

    private static void begin(int width, int height, Runnable projection) {
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        GL11.glMatrixMode(GL11.GL_PROJECTION);
        GL11.glPushMatrix();
        GL11.glLoadIdentity();
        projection.run();
        GL11.glMatrixMode(GL11.GL_MODELVIEW);
        GL11.glPushMatrix();
        GL11.glLoadIdentity();
        GL11.glViewport(0, 0, width, height);
        GL11.glColor4f(1, 1, 1, 1);
        GL11.glEnable(GL11.GL_TEXTURE_2D);
    }

    private static void end() {
        GL11.glMatrixMode(GL11.GL_PROJECTION);
        GL11.glPopMatrix();
        GL11.glMatrixMode(GL11.GL_MODELVIEW);
        GL11.glPopMatrix();
        GL11.glPopAttrib();
        net.minecraft.client.renderer.GlStateManager.bindTexture(0);
        net.minecraft.client.renderer.GlStateManager.color(1, 1, 1, 1);
    }

    /** Checks what needs no window: the turn out of a matrix and the text's marks. */
    static void check() {
        float c = (float) Math.cos(Math.PI / 6);
        float s = 0.5f;
        float[] about = {2 * c, 0, -2 * s, 0, 0, 2, 0, 0, 2 * s, 0, 2 * c, 0, 0, 0, 0, 1}; // 30 degrees about y, twice as large
        JsonArray turn = turn(about, new float[] {2, 2, 2});
        if (Math.abs(turn.get(1).getAsDouble() - 1) > 1e-3 || Math.abs(turn.get(3).getAsDouble() - 30) > 1e-2) {
            throw new AssertionError(turn);
        }
        String text = text("a\u00a7cb").toString();
        if (!text.equals("{\"text\":\"\",\"extra\":[{\"text\":\"a\"},{\"text\":\"b\",\"color\":\"red\"}]}")) {
            throw new AssertionError(text);
        }
    }
}
