package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.gui.ActiveTextCollector;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.TextAlignment;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.inventory.tooltip.TooltipComponent;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fStack;

/**
 * What a mod's screen draws in one frame, as Horizon draws it. Minecraft's screens and widgets
 * draw through a {@code GuiGraphicsExtractor}; this one records each call (rectangles, text,
 * sprites, textures, clips, tooltips) as a JSON draw op instead of filling the GPU's render
 * state, and Horizon's Copperbrew mod replays them with its own GUI drawing, which follows
 * Minecraft's (nine-sliced sprites, the same font).
 *
 * <p>Ops: {@code fill [x0,y0,x1,y1] c}, {@code grad [x0,y0,x1,y1] top bottom}, {@code text
 * at [x,y] t (a text) c sh}, {@code sprite n r [x,y,w,h] c} (a whole GUI sprite, drawn as its
 * {@code gui.scaling} says), {@code region n r reg [sw,sh,u,v] c}, {@code blit tex r uv src tex_size
 * c}, {@code item id count at}, {@code clip r}, {@code unclip}, {@code tip lines at}. An op drawn
 * under a scaled pose carries {@code pose [sx,sy,tx,ty]}; under a translation only, its coordinates
 * are moved.
 *
 * <p>Allocated without a constructor, like {@link BridgeLevel}.
 */
public class BridgeGraphics extends GuiGraphicsExtractor {
    private BridgeClient client;
    private JsonArray ops;
    private int width;
    private int height;
    private JsonObject tooltip;

    @SuppressWarnings("unused")
    private BridgeGraphics() {
        super(null, null, 0, 0);
        throw new AssertionError("allocated, never constructed");
    }

    static BridgeGraphics create(BridgeClient client, int width, int height, int mouseX, int mouseY)
            throws ReflectiveOperationException {
        BridgeGraphics g = Allocate.instance(BridgeGraphics.class);
        g.client = client;
        g.ops = new JsonArray();
        g.clips = new java.util.ArrayDeque<>();
        g.width = width;
        g.height = height;
        set(g, "minecraft", client.minecraft);
        set(g, "pose", new Matrix3x2fStack(16));
        set(g, "mouseX", mouseX);
        set(g, "mouseY", mouseY);
        return g;
    }

    private static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        Field f = GuiGraphicsExtractor.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    /** The frame's ops, the tooltip last. */
    /** After a screen failed partway through a frame: its open clips closed, as drawing stopped. */
    void unwind() {
        while (!clips.isEmpty()) {
            disableScissor();
        }
    }

    JsonArray ops() {
        if (tooltip != null) {
            ops.add(tooltip);
            tooltip = null;
        }
        return ops;
    }

    // --- placement ---

    private Matrix3x2f matrix() {
        return pose();
    }

    private boolean scaled() {
        Matrix3x2f m = matrix();
        return m.m00 != 1 || m.m11 != 1 || m.m01 != 0 || m.m10 != 0;
    }

    /** An op at the current pose: translated coordinates, or a pose entry when scaled. */
    private JsonObject op(String name) {
        JsonObject o = new JsonObject();
        o.addProperty("o", name);
        if (scaled()) {
            Matrix3x2f m = matrix();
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

    /** Self-check of {@link #owner}: {@code java -ea -cp <this jar>;<Minecraft's classpath> ...BridgeGraphics}. */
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
        Matrix3x2f m = matrix();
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

    // --- size, strata, cursor ---

    @Override
    public int guiWidth() {
        return width;
    }

    @Override
    public int guiHeight() {
        return height;
    }

    @Override
    public void nextStratum() {
    }

    @Override
    public void blurBeforeThisStratum() {
        op("blur");
    }

    @Override
    public void requestCursor(com.mojang.blaze3d.platform.cursor.CursorType cursor) {
    }

    @Override
    public void applyCursor(com.mojang.blaze3d.platform.Window window) {
    }

    // --- clips ---

    private java.util.ArrayDeque<int[]> clips;

    @Override
    public void enableScissor(int x0, int y0, int x1, int y1) {
        float[] a = at(x0, y0);
        float[] b = at(x1, y1);
        clips.push(new int[] {(int) a[0], (int) a[1], (int) b[0], (int) b[1]});
        op("clip").add("r", array(a[0], a[1], b[0], b[1]));
    }

    @Override
    public void disableScissor() {
        clips.poll();
        op("unclip");
    }

    @Override
    public boolean containsPointInScissor(int x, int y) {
        int[] c = clips.peek();
        return c == null || (x >= c[0] && x < c[2] && y >= c[1] && y < c[3]);
    }

    // --- rectangles ---

    @Override
    public void fill(int x0, int y0, int x1, int y1, int color) {
        JsonObject o = op("fill");
        o.add("r", corners(x0, y0, x1, y1));
        o.addProperty("c", color);
    }

    @Override
    public void fill(RenderPipeline pipeline, int x0, int y0, int x1, int y1, int color) {
        fill(x0, y0, x1, y1, color);
    }

    @Override
    public void fill(RenderPipeline pipeline, TextureSetup texture, int x0, int y0, int x1, int y1) {
        fill(x0, y0, x1, y1, 0xFFFFFFFF);
    }

    @Override
    public void fillGradient(int x0, int y0, int x1, int y1, int top, int bottom) {
        JsonObject o = op("grad");
        o.add("r", corners(x0, y0, x1, y1));
        o.addProperty("t", top);
        o.addProperty("b", bottom);
    }

    @Override
    public void textHighlight(int x0, int y0, int x1, int y1, boolean invert) {
        fill(x0, y0, x1, y1, 0xFF0000FF);
    }

    // --- text ---

    private void textOp(JsonObject text, float x, float y, int color, boolean shadow) {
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

    @Override
    public void text(Font font, String text, int x, int y, int color, boolean shadow) {
        if (text != null) {
            textOp(BridgeText.of(FormattedCharSequence.forward(text, net.minecraft.network.chat.Style.EMPTY)), x, y, color, shadow);
        }
    }

    @Override
    public void text(Font font, FormattedCharSequence text, int x, int y, int color, boolean shadow) {
        textOp(BridgeText.of(text), x, y, color, shadow);
    }

    @Override
    public void text(Font font, Component text, int x, int y, int color, boolean shadow) {
        text(font, text.getVisualOrderText(), x, y, color, shadow);
    }

    @Override
    public void text(Font font, String text, int x, int y, int color) {
        text(font, text, x, y, color, true);
    }

    @Override
    public void text(Font font, FormattedCharSequence text, int x, int y, int color) {
        text(font, text, x, y, color, true);
    }

    @Override
    public void text(Font font, Component text, int x, int y, int color) {
        text(font, text, x, y, color, true);
    }

    @Override
    public void centeredText(Font font, String text, int x, int y, int color) {
        text(font, text, x - font.width(text) / 2, y, color, true);
    }

    @Override
    public void centeredText(Font font, Component text, int x, int y, int color) {
        FormattedCharSequence s = text.getVisualOrderText();
        text(font, s, x - font.width(s) / 2, y, color, true);
    }

    @Override
    public void centeredText(Font font, FormattedCharSequence text, int x, int y, int color) {
        text(font, text, x - font.width(text) / 2, y, color, true);
    }

    @Override
    public ActiveTextCollector textRenderer() {
        return new Collector(1.0f);
    }

    @Override
    public ActiveTextCollector textRenderer(GuiGraphicsExtractor.HoveredTextEffects effects) {
        return new Collector(1.0f);
    }

    @Override
    public ActiveTextCollector textRenderer(GuiGraphicsExtractor.HoveredTextEffects effects,
            java.util.function.Consumer<net.minecraft.network.chat.Style> hovered) {
        return new Collector(1.0f);
    }

    @Override
    public ActiveTextCollector textRendererForWidget(net.minecraft.client.gui.components.AbstractWidget widget,
            GuiGraphicsExtractor.HoveredTextEffects effects) {
        return new Collector(widget.getAlpha());
    }

    /** The text collector widgets draw their labels through. */
    private final class Collector implements ActiveTextCollector {
        private ActiveTextCollector.Parameters parameters;

        Collector(float alpha) {
            parameters = new ActiveTextCollector.Parameters(new Matrix3x2f(pose()), alpha, null);
        }

        @Override
        public ActiveTextCollector.Parameters defaultParameters() {
            return parameters;
        }

        @Override
        public void defaultParameters(ActiveTextCollector.Parameters parameters) {
            this.parameters = parameters;
        }

        @Override
        public void accept(TextAlignment alignment, int x, int y, ActiveTextCollector.Parameters p, FormattedCharSequence text) {
            Font font = client.font;
            int w = font.width(text);
            int left = switch (alignment) {
                case LEFT -> x;
                case CENTER -> x - w / 2;
                case RIGHT -> x - w;
            };
            int alpha = Math.round(Math.clamp(p.opacity(), 0f, 1f) * 255);
            text(font, text, left, y, (alpha << 24) | 0xFFFFFF, true);
        }

        @Override
        public void acceptScrolling(Component text, int centerX, int left, int right, int top, int bottom,
                ActiveTextCollector.Parameters p) {
            Font font = client.font;
            FormattedCharSequence s = text.getVisualOrderText();
            int w = font.width(s);
            int y = (top + bottom - 9) / 2 + 1;
            int alpha = Math.round(Math.clamp(p.opacity(), 0f, 1f) * 255);
            int color = (alpha << 24) | 0xFFFFFF;
            if (w <= right - left) {
                int x = Math.clamp(centerX - w / 2, left, right - w);
                text(font, s, x, y, color, true);
            } else {
                enableScissor(left, top, right, bottom);
                text(font, s, left, y, color, true);
                disableScissor();
            }
        }
    }

    // --- sprites and textures ---

    private void spriteOp(Identifier sprite, int x, int y, int w, int h, int color) {
        if (w <= 0 || h <= 0) {
            return;
        }
        JsonObject o = op("sprite");
        o.addProperty("n", sprite.toString());
        o.add("r", rect(x, y, w, h));
        o.addProperty("c", color);
    }

    /**
     * A sprite of a texture atlas (a stand-in of {@link BridgeAtlas}): the GUI atlas's by its sprite
     * name; any other's as a plain draw of its texture, first frame.
     */
    private void atlasSprite(net.minecraft.client.renderer.texture.TextureAtlasSprite sprite, int x, int y, int w, int h, int color) {
        Identifier name = sprite.contents().name();
        if (sprite.atlasLocation().getPath().contains("atlas/gui")) {
            spriteOp(name, x, y, w, h, color);
            return;
        }
        int[] size = BridgeAtlas.size(name);
        blit(null, Identifier.fromNamespaceAndPath(name.getNamespace(), "textures/" + name.getPath() + ".png"),
                x, y, 0, 0, w, h, size[0], size[1], size[0], size[2], color);
    }

    @Override
    public void blitSprite(RenderPipeline pipeline, net.minecraft.client.renderer.texture.TextureAtlasSprite sprite, int x, int y, int w, int h) {
        atlasSprite(sprite, x, y, w, h, 0xFFFFFFFF);
    }

    @Override
    public void blitSprite(RenderPipeline pipeline, net.minecraft.client.renderer.texture.TextureAtlasSprite sprite, int x, int y, int w, int h,
            int color) {
        atlasSprite(sprite, x, y, w, h, color);
    }

    @Override
    public void blitSprite(RenderPipeline pipeline, Identifier sprite, int x, int y, int w, int h) {
        spriteOp(sprite, x, y, w, h, 0xFFFFFFFF);
    }

    @Override
    public void blitSprite(RenderPipeline pipeline, Identifier sprite, int x, int y, int w, int h, float alpha) {
        spriteOp(sprite, x, y, w, h, (Math.round(Math.clamp(alpha, 0f, 1f) * 255) << 24) | 0xFFFFFF);
    }

    @Override
    public void blitSprite(RenderPipeline pipeline, Identifier sprite, int x, int y, int w, int h, int color) {
        spriteOp(sprite, x, y, w, h, color);
    }

    @Override
    public void blitSprite(RenderPipeline pipeline, Identifier sprite, int spriteW, int spriteH, int u, int v, int x, int y,
            int w, int h) {
        blitSprite(pipeline, sprite, spriteW, spriteH, u, v, x, y, w, h, 0xFFFFFFFF);
    }

    @Override
    public void blitSprite(RenderPipeline pipeline, Identifier sprite, int spriteW, int spriteH, int u, int v, int x, int y,
            int w, int h, int color) {
        if (w <= 0 || h <= 0) {
            return;
        }
        JsonObject o = op("region");
        o.addProperty("n", sprite.toString());
        o.add("r", rect(x, y, w, h));
        o.add("reg", array(spriteW, spriteH, u, v));
        o.addProperty("c", color);
    }

    @Override
    public void blit(RenderPipeline pipeline, Identifier texture, int x, int y, float u, float v, int w, int h, int texW,
            int texH) {
        blit(pipeline, texture, x, y, u, v, w, h, w, h, texW, texH, 0xFFFFFFFF);
    }

    @Override
    public void blit(RenderPipeline pipeline, Identifier texture, int x, int y, float u, float v, int w, int h, int texW,
            int texH, int color) {
        blit(pipeline, texture, x, y, u, v, w, h, w, h, texW, texH, color);
    }

    @Override
    public void blit(RenderPipeline pipeline, Identifier texture, int x, int y, float u, float v, int w, int h, int srcW,
            int srcH, int texW, int texH) {
        blit(pipeline, texture, x, y, u, v, w, h, srcW, srcH, texW, texH, 0xFFFFFFFF);
    }

    @Override
    public void blit(RenderPipeline pipeline, Identifier texture, int x, int y, float u, float v, int w, int h, int srcW,
            int srcH, int texW, int texH, int color) {
        JsonObject o = op("blit");
        String path = texture.getPath();
        if (path.startsWith("textures/")) {
            path = path.substring("textures/".length());
        }
        if (path.endsWith(".png")) {
            path = path.substring(0, path.length() - 4);
        }
        // Horizon names Minecraft's own textures without their namespace (gui/container/...).
        o.addProperty("tex", "minecraft".equals(texture.getNamespace()) ? path : texture.getNamespace() + ":" + path);
        o.add("r", rect(x, y, w, h));
        o.add("uv", array(u, v));
        o.add("src", array(srcW, srcH));
        o.add("size", array(texW, texH));
        o.addProperty("c", color);
    }

    /**
     * A part of a texture by fractions of it (Mantle's screens draw their backgrounds so): as a
     * blit in the texture's own pixels, its size read from the file.
     */
    @Override
    public void blit(Identifier texture, int x0, int y0, int x1, int y1, float u0, float u1, float v0, float v1) {
        // A sprite's coordinates on an atlas (a fluid in a gauge): drawn from the sprite's own texture.
        var sprite = u0 >= 1f ? BridgeAtlas.spriteAt((u0 + u1) / 2f) : null;
        if (sprite != null) {
            int index = (int) Math.floor((u0 + u1) / 2f);
            float frame = sprite.getV1() > 0 ? sprite.getV1() : 1f;
            Identifier name = sprite.contents().name();
            texture = Identifier.fromNamespaceAndPath(name.getNamespace(), "textures/" + name.getPath() + ".png");
            u0 -= index;
            u1 -= index;
            v0 /= frame;
            v1 /= frame;
            int[] size = BridgeAtlas.size(name);
            int texW = size[0];
            int texH = size[1];
            blit(null, texture, x0, y0, u0 * texW, v0 * texH, x1 - x0, y1 - y0,
                    Math.round((u1 - u0) * texW), Math.round((v1 - v0) * texH), texW, texH, 0xFFFFFFFF);
            return;
        }
        String path = texture.getPath();
        if (path.startsWith("textures/")) {
            path = path.substring("textures/".length());
        }
        if (path.endsWith(".png")) {
            path = path.substring(0, path.length() - 4);
        }
        int[] size = BridgeAtlas.size(Identifier.fromNamespaceAndPath(texture.getNamespace(), path));
        int texW = size[0];
        int texH = size[2];
        blit(null, texture, x0, y0, u0 * texW, v0 * texH, x1 - x0, y1 - y0,
                Math.round((u1 - u0) * texW), Math.round((v1 - v0) * texH), texW, texH, 0xFFFFFFFF);
    }

    /**
     * A creature shown in a screen (an inventory's preview): Horizon's screens have no way to draw
     * one yet, so it is left out and the rest of the screen drawn.
     */
    @Override
    public void entity(net.minecraft.client.renderer.entity.state.EntityRenderState state, float scale,
            org.joml.Vector3fc translation, org.joml.Quaternionfc rotation, org.joml.Quaternionfc cameraAngle,
            int x0, int y0, int x1, int y1) {
    }

    // --- items ---

    private void itemOp(ItemStack stack, int x, int y) {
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

    @Override
    public void item(ItemStack stack, int x, int y) {
        itemOp(stack, x, y);
    }

    @Override
    public void item(ItemStack stack, int x, int y, int seed) {
        itemOp(stack, x, y);
    }

    @Override
    public void item(net.minecraft.world.entity.LivingEntity owner, ItemStack stack, int x, int y, int seed) {
        itemOp(stack, x, y);
    }

    @Override
    public void fakeItem(ItemStack stack, int x, int y) {
        itemOp(stack, x, y);
    }

    @Override
    public void fakeItem(ItemStack stack, int x, int y, int seed) {
        itemOp(stack, x, y);
    }

    @Override
    public void itemDecorations(Font font, ItemStack stack, int x, int y, String count) {
        if (stack.isEmpty()) {
            return;
        }
        String shown = count != null ? count : stack.getCount() == 1 ? null : String.valueOf(stack.getCount());
        if (shown != null) {
            text(font, shown, x + 19 - 2 - font.width(shown), y + 6 + 3, 0xFFFFFFFF, true);
        }
    }

    @Override
    public void itemDecorations(Font font, ItemStack stack, int x, int y) {
        itemDecorations(font, stack, x, y, null);
    }

    // --- tooltips ---

    private void tooltipOp(List<JsonObject> lines, int x, int y) {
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

    @Override
    public void setTooltipForNextFrame(Component text, int x, int y) {
        tooltipOp(List.of(BridgeText.of(text.getVisualOrderText())), x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, Component text, int x, int y) {
        setTooltipForNextFrame(text, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, Component text, int x, int y, Identifier background) {
        setTooltipForNextFrame(text, x, y);
    }

    @Override
    public void setTooltipForNextFrame(List<FormattedCharSequence> lines, int x, int y) {
        tooltipOp(lines.stream().map(BridgeText::of).toList(), x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<? extends FormattedCharSequence> lines, int x, int y) {
        tooltipOp(lines.stream().map(l -> BridgeText.of((FormattedCharSequence) l)).toList(), x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<? extends FormattedCharSequence> lines, int x, int y,
            Identifier background) {
        setTooltipForNextFrame(font, lines, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<Component> lines, Optional<TooltipComponent> image, int x, int y) {
        tooltipOp(lines.stream().map(l -> BridgeText.of(l.getVisualOrderText())).toList(), x, y);
    }

    // Container screens' item tooltips (AbstractContainerScreen.extractTooltip) come by these.
    @Override
    public void setTooltipForNextFrame(Font font, List<Component> lines, Optional<TooltipComponent> image, int x, int y,
            Identifier background) {
        setTooltipForNextFrame(font, lines, image, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<Component> lines, Optional<TooltipComponent> image, int x, int y,
            Identifier background, boolean focused) {
        setTooltipForNextFrame(font, lines, image, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<FormattedCharSequence> lines, Optional<TooltipComponent> image,
            net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipPositioner positioner, int x, int y,
            boolean focused, Identifier background) {
        tooltipOp(lines.stream().map(BridgeText::of).toList(), x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<FormattedCharSequence> lines,
            net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipPositioner positioner, int x, int y,
            boolean focused) {
        tooltipOp(lines.stream().map(BridgeText::of).toList(), x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, ItemStack stack, int x, int y) {
        var foreign = BridgePlayer.foreign(stack);
        if (foreign != null) {
            // Another loader's mods' item: its name, as the language files have it.
            setTooltipForNextFrame(font, List.of(BridgePlayer.foreignName(BridgePlayer.shownId(stack))), Optional.empty(), x, y);
            return;
        }
        setTooltipForNextFrame(font, net.minecraft.client.gui.screens.Screen.getTooltipFromItem(client.minecraft, stack),
                stack.getTooltipImage(), x, y);
    }

    @Override
    public void setComponentTooltipForNextFrame(Font font, List<Component> lines, int x, int y) {
        setTooltipForNextFrame(font, lines, Optional.empty(), x, y);
    }

    @Override
    public void setComponentTooltipForNextFrame(Font font, List<Component> lines, int x, int y, Identifier background) {
        setTooltipForNextFrame(font, lines, Optional.empty(), x, y);
    }

    @Override
    public void extractDeferredElements(int mouseX, int mouseY, float partialTick) {
    }
}
