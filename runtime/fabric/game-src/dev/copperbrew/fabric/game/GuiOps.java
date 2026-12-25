package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.List;
import java.util.function.Supplier;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix3x2f;

/**
 * The draw ops of one frame of a screen or the HUD, whatever class a version of Minecraft draws
 * them through ({@link BridgeGraphics}).
 *
 * <p>Ops: {@code fill [x0,y0,x1,y1] c}, {@code grad [x0,y0,x1,y1] top bottom}, {@code text
 * at [x,y] t (a text) c sh}, {@code sprite n r [x,y,w,h] c} (a whole GUI sprite, drawn as its
 * {@code gui.scaling} says), {@code region n r reg [sw,sh,u,v] c}, {@code blit tex r uv src tex_size
 * c}, {@code item id count at}, {@code clip r}, {@code unclip}, {@code tip lines at}. An op drawn
 * under a scaled pose carries {@code pose [sx,sy,tx,ty]}; under a translation only, its coordinates
 * are moved.
 */
final class GuiOps {
    private final JsonArray ops = new JsonArray();
    private final Supplier<Matrix3x2f> pose;
    private JsonObject tooltip;

    GuiOps(Supplier<Matrix3x2f> pose) {
        this.pose = pose;
    }

    /** After a screen failed partway through a frame: its open clips closed, as drawing stopped. */
    void unwind() {
        while (!clips.isEmpty()) {
            unclip();
        }
    }

    /** The frame's ops, the tooltip last. */
    JsonArray ops() {
        if (tooltip != null) {
            ops.add(tooltip);
            tooltip = null;
        }
        return ops;
    }

    // --- placement ---

    private boolean scaled() {
        Matrix3x2f m = pose.get();
        return m.m00 != 1 || m.m11 != 1 || m.m01 != 0 || m.m10 != 0;
    }

    /** An op at the current pose: translated coordinates, or a pose entry when scaled. */
    JsonObject op(String name) {
        JsonObject o = new JsonObject();
        o.addProperty("o", name);
        if (scaled()) {
            Matrix3x2f m = pose.get();
            JsonArray pose = new JsonArray();
            pose.add(m.m00);
            pose.add(m.m11);
            pose.add(m.m20);
            pose.add(m.m21);
            o.add("pose", pose);
        }
        if (!modsOnly || drawnByMod()) {
            ops.add(o);
        }
        return o;
    }

    /** The HUD: only what mods draw is kept, Horizon draws Minecraft's part itself. */
    boolean modsOnly;

    private static final String[] NOT_MODS = {"net.minecraft.", "com.mojang.", "java.", "jdk.", "net.fabricmc.",
            "net.neoforged.", "dev.copperbrew.", "com.llamalad7.", "org.spongepowered."};

    /** Whether the nearest caller that draws for itself is a mod's class, or a mod's hook merged into the HUD. */
    private static boolean drawnByMod() {
        return StackWalker.getInstance().walk(frames -> frames.map(f -> owner(f.getClassName(), f.getMethodName()))
                .filter(java.util.Objects::nonNull).findFirst()).orElse(false);
    }

    /** Self-check of {@link #owner}: {@code java -ea -cp <this jar>;<Minecraft's classpath> ...GuiOps}. */
    public static void main(String[] args) {
        String hud = "net.minecraft.client.gui.Hud";
        assert !owner(hud, "extractFood") && owner(hud, "handler$zab000$appleskin$onFood");
        assert owner(hud, "wrapOperation$abc000$fabric-rendering-v1$wrapChat") == null && owner(hud, "lambda$extractChat$0") == null;
        assert owner("net.minecraft.client.gui.components.ChatComponent", "render") == null;
        assert owner("snownee.jade.overlay.OverlayRenderer", "lambda$draw$0");
        System.out.println("ok");
    }

    /** True for a mod's method, false for the HUD's own, null for helpers either may have called. */
    static Boolean owner(String type, String method) {
        // Mixin names a hook it merges "handler$xyz000$modid$name" ("wrapOperation$...", "redirect$...").
        if (method.indexOf('$') > 0 && !method.startsWith("lambda$") && type.startsWith("net.minecraft.")) {
            return method.contains("$fabric-") ? null : true;
        }
        for (String prefix : NOT_MODS) {
            if (type.startsWith(prefix)) {
                return type.equals("net.minecraft.client.gui.Hud") && !method.startsWith("lambda$") ? false : null;
            }
        }
        return true;
    }

    private float[] at(float x, float y) {
        if (scaled()) {
            return new float[] {x, y};
        }
        Matrix3x2f m = pose.get();
        return new float[] {x + m.m20, y + m.m21};
    }

    private static JsonArray array(float... values) {
        JsonArray a = new JsonArray();
        for (float v : values) {
            if (v == Math.rint(v)) {
                a.add((int) v);
            } else {
                a.add(v);
            }
        }
        return a;
    }

    private JsonArray corners(float x0, float y0, float x1, float y1) {
        float[] a = at(Math.min(x0, x1), Math.min(y0, y1));
        float[] b = at(Math.max(x0, x1), Math.max(y0, y1));
        return array(a[0], a[1], b[0], b[1]);
    }

    private JsonArray rect(float x, float y, float w, float h) {
        float[] a = at(x, y);
        return array(a[0], a[1], w, h);
    }

    // --- clips ---

    private final java.util.ArrayDeque<int[]> clips = new java.util.ArrayDeque<>();

    void clip(int x0, int y0, int x1, int y1) {
        float[] a = at(x0, y0);
        float[] b = at(x1, y1);
        clips.push(new int[] {(int) a[0], (int) a[1], (int) b[0], (int) b[1]});
        op("clip").add("r", array(a[0], a[1], b[0], b[1]));
    }

    void unclip() {
        clips.poll();
        op("unclip");
    }

    /** Whether a point is inside the innermost clip, if there is one. */
    boolean unclipped(int x, int y) {
        int[] c = clips.peek();
        return c == null || (x >= c[0] && x < c[2] && y >= c[1] && y < c[3]);
    }

    // --- what is drawn ---

    void fill(int x0, int y0, int x1, int y1, int color) {
        JsonObject o = op("fill");
        o.add("r", corners(x0, y0, x1, y1));
        o.addProperty("c", color);
    }

    void gradient(int x0, int y0, int x1, int y1, int top, int bottom) {
        JsonObject o = op("grad");
        o.add("r", corners(x0, y0, x1, y1));
        o.addProperty("t", top);
        o.addProperty("b", bottom);
    }

    void text(JsonObject text, float x, float y, int color, boolean shadow) {
        if ((color >>> 24) == 0) {
            return;
        }
        JsonObject o = op("text");
        float[] a = at(x, y);
        o.add("at", array(a[0], a[1]));
        o.add("t", text);
        o.addProperty("c", color);
        o.addProperty("sh", shadow);
    }

    void sprite(Identifier sprite, int x, int y, int w, int h, int color) {
        if (w <= 0 || h <= 0) {
            return;
        }
        JsonObject o = op("sprite");
        o.addProperty("n", sprite.toString());
        o.add("r", rect(x, y, w, h));
        o.addProperty("c", color);
    }

    void region(Identifier sprite, int spriteW, int spriteH, int u, int v, int x, int y, int w, int h, int color) {
        if (w <= 0 || h <= 0) {
            return;
        }
        JsonObject o = op("region");
        o.addProperty("n", sprite.toString());
        o.add("r", rect(x, y, w, h));
        o.add("reg", array(spriteW, spriteH, u, v));
        o.addProperty("c", color);
    }

    private static String path(Identifier texture) {
        String path = texture.getPath();
        path = path.startsWith("textures/") ? path.substring("textures/".length()) : path;
        return path.endsWith(".png") ? path.substring(0, path.length() - 4) : path;
    }

    /**
     * A model's face, a slanted rectangle: {@code at} its corners on the screen (x, y and a depth that grows
     * towards the player), {@code uv} their places on the texture, 0 to 1. Lit from above and before it, as
     * Minecraft lights models on a screen.
     */
    void face(String texture, float[] at, float[] uv, int color) {
        if (Math.abs(at[0] + at[6] - at[3] - at[9]) + Math.abs(at[1] + at[7] - at[4] - at[10]) > 0.5f) {
            return; // shortcut: a face that is no slanted rectangle is left out, until Horizon's screens take four corners
        }
        // Its second corner is along the texture's width, and its sides turn as the screen's do.
        int along = Math.abs(uv[2] - uv[0]) > Math.abs(uv[6] - uv[0]) ? 1 : 3;
        int down = 4 - along;
        int from = 0;
        float turn = (at[along * 3] - at[0]) * (at[down * 3 + 1] - at[1]) - (at[along * 3 + 1] - at[1]) * (at[down * 3] - at[0]);
        if (Math.abs(turn) < 0.01f) {
            return; // seen from its edge
        }
        if (turn < 0) {
            from = along;
            along = 0;
            down = 2;
        }
        float[] a = {at[along * 3] - at[from * 3], at[along * 3 + 1] - at[from * 3 + 1], at[along * 3 + 2] - at[from * 3 + 2]};
        float[] d = {at[down * 3] - at[from * 3], at[down * 3 + 1] - at[from * 3 + 1], at[down * 3 + 2] - at[from * 3 + 2]};
        float nx = a[1] * d[2] - a[2] * d[1];
        float ny = a[2] * d[0] - a[0] * d[2];
        float nz = Math.abs(turn);
        double length = Math.sqrt(nx * nx + ny * ny + nz * nz);
        double lit = Math.min(1, 0.4 + 0.6 * (Math.max(0, 0.16 * nx - 0.81 * ny + 0.57 * nz) + Math.max(0, -0.16 * nx - 0.81 * ny + 0.57 * nz)) / length);
        int shade = color & 0xFF000000 | (int) ((color >> 16 & 255) * lit) << 16 | (int) ((color >> 8 & 255) * lit) << 8 | (int) ((color & 255) * lit);
        JsonObject o = new JsonObject();
        o.addProperty("o", "blit");
        o.addProperty("tex", texture);
        o.add("r", array(0, 0, 1, 1));
        o.add("sides", array(at[from * 3], at[from * 3 + 1], a[0], a[1], d[0], d[1]));
        int whole = 1024;
        o.add("uv", array(uv[from * 2] * whole, uv[from * 2 + 1] * whole));
        o.add("src", array(Math.round((uv[along * 2] - uv[from * 2]) * whole), Math.round((uv[down * 2 + 1] - uv[from * 2 + 1]) * whole)));
        o.add("size", array(whole, whole));
        o.addProperty("c", shade);
        if (!modsOnly) {
            ops.add(o);
        }
    }

    void blit(Identifier texture, int x, int y, float u, float v, int w, int h, int srcW, int srcH, int texW, int texH, int color) {
        JsonObject o = op("blit");
        String path = path(texture);
        // Horizon names Minecraft's own textures without their namespace (gui/container/...).
        o.addProperty("tex", "minecraft".equals(texture.getNamespace()) ? path : texture.getNamespace() + ":" + path);
        o.add("r", rect(x, y, w, h));
        o.add("uv", array(u, v));
        o.add("src", array(srcW, srcH));
        o.add("size", array(texW, texH));
        o.addProperty("c", color);
    }

    /** A part of a texture by fractions of it, its size read from the file. */
    void part(Identifier texture, int x0, int y0, int x1, int y1, float u0, float u1, float v0, float v1) {
        int[] size = BridgeAtlas.size(Identifier.fromNamespaceAndPath(texture.getNamespace(), path(texture)));
        int texW = size[0];
        int texH = size[2];
        blit(texture, x0, y0, u0 * texW, v0 * texH, x1 - x0, y1 - y0,
                Math.round((u1 - u0) * texW), Math.round((v1 - v0) * texH), texW, texH, 0xFFFFFFFF);
    }

    void item(ItemStack stack, int x, int y) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        JsonObject o = op("item");
        o.addProperty("id", BridgePlayer.shownId(stack));
        o.addProperty("count", stack.getCount());
        // A stack with data of its own (a tool's materials, a dye) is sent whole, so it draws
        // as the stack does in Horizon's own slots: its model may depend on that data.
        if (!stack.getComponentsPatch().isEmpty() && BridgePlayer.shownId(stack).equals(
                net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).toString())) {
            try {
                net.minecraft.world.item.ItemStack.CODEC.encodeStart(
                        HorizonExport.registries().createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE), stack)
                        .result().ifPresent(tag -> o.addProperty("stack", tag.toString()));
            } catch (RuntimeException e) {
                // Drawn by its id.
            }
        }
        float[] a = at(x, y);
        o.add("at", array(a[0], a[1]));
    }

    void tip(List<JsonObject> lines, int x, int y) {
        if (lines.isEmpty()) {
            return;
        }
        JsonObject o = new JsonObject();
        o.addProperty("o", "tip");
        JsonArray a = new JsonArray();
        lines.forEach(a::add);
        o.add("lines", a);
        o.add("at", array(x, y));
        tooltip = o;
    }
}
