package dev.copperbrew.fabric.game;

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
 * <p>The ops are {@link GuiOps}'s.
 *
 * <p>Allocated without a constructor, like {@link BridgeLevel}.
 */
public class BridgeGraphics extends GuiGraphicsExtractor {
    private BridgeClient client;
    GuiOps draw;
    private int width;
    private int height;

    @SuppressWarnings("unused")
    private BridgeGraphics() {
        super(null, null, 0, 0);
        throw new AssertionError("allocated, never constructed");
    }

    static BridgeGraphics create(BridgeClient client, int width, int height, int mouseX, int mouseY)
            throws ReflectiveOperationException {
        BridgeGraphics g = Allocate.instance(BridgeGraphics.class);
        g.client = client;
        g.draw = new GuiOps(g::pose);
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
        draw.op("blur");
    }

    @Override
    public void requestCursor(com.mojang.blaze3d.platform.cursor.CursorType cursor) {
    }

    @Override
    public void applyCursor(com.mojang.blaze3d.platform.Window window) {
    }

    // --- clips ---

    @Override
    public void enableScissor(int x0, int y0, int x1, int y1) {
        draw.clip(x0, y0, x1, y1);
    }

    @Override
    public void disableScissor() {
        draw.unclip();
    }

    @Override
    public boolean containsPointInScissor(int x, int y) {
        return draw.unclipped(x, y);
    }

    // --- rectangles ---

    @Override
    public void fill(int x0, int y0, int x1, int y1, int color) {
        draw.fill(x0, y0, x1, y1, color);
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
        draw.gradient(x0, y0, x1, y1, top, bottom);
    }

    @Override
    public void textHighlight(int x0, int y0, int x1, int y1, boolean invert) {
        fill(x0, y0, x1, y1, 0xFF0000FF);
    }

    // --- text ---

    @Override
    public void text(Font font, String text, int x, int y, int color, boolean shadow) {
        if (text != null) {
            draw.text(BridgeText.of(FormattedCharSequence.forward(text, net.minecraft.network.chat.Style.EMPTY)), x, y, color, shadow);
        }
    }

    @Override
    public void text(Font font, FormattedCharSequence text, int x, int y, int color, boolean shadow) {
        draw.text(BridgeText.of(text), x, y, color, shadow);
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

    private void atlasSprite(net.minecraft.client.renderer.texture.TextureAtlasSprite sprite, int x, int y, int w, int h, int color) {
        Identifier name = sprite.contents().name();
        if (sprite.atlasLocation().getPath().contains("atlas/gui")) {
            draw.sprite(name, x, y, w, h, color);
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
        draw.sprite(sprite, x, y, w, h, 0xFFFFFFFF);
    }

    @Override
    public void blitSprite(RenderPipeline pipeline, Identifier sprite, int x, int y, int w, int h, float alpha) {
        draw.sprite(sprite, x, y, w, h, (Math.round(Math.clamp(alpha, 0f, 1f) * 255) << 24) | 0xFFFFFF);
    }

    @Override
    public void blitSprite(RenderPipeline pipeline, Identifier sprite, int x, int y, int w, int h, int color) {
        draw.sprite(sprite, x, y, w, h, color);
    }

    @Override
    public void blitSprite(RenderPipeline pipeline, Identifier sprite, int spriteW, int spriteH, int u, int v, int x, int y,
            int w, int h) {
        blitSprite(pipeline, sprite, spriteW, spriteH, u, v, x, y, w, h, 0xFFFFFFFF);
    }

    @Override
    public void blitSprite(RenderPipeline pipeline, Identifier sprite, int spriteW, int spriteH, int u, int v, int x, int y,
            int w, int h, int color) {
        draw.region(sprite, spriteW, spriteH, u, v, x, y, w, h, color);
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
        draw.blit(texture, x, y, u, v, w, h, srcW, srcH, texW, texH, color);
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
        draw.part(texture, x0, y0, x1, y1, u0, u1, v0, v1);
    }

    /** A creature shown in a screen (an inventory's preview), face by face. shortcut: without what it holds, until items can turn on a screen. */
    @Override
    public void entity(net.minecraft.client.renderer.entity.state.EntityRenderState state, float scale,
            org.joml.Vector3fc translation, org.joml.Quaternionfc rotation, org.joml.Quaternionfc cameraAngle,
            int x0, int y0, int x1, int y1) {
        var pose = new com.mojang.blaze3d.vertex.PoseStack();
        pose.translate((x0 + x1) / 2f, (y0 + y1) / 2f, 0); // as GuiEntityRenderer places it
        pose.scale(scale, scale, -scale);
        pose.translate(translation.x(), translation.y(), translation.z());
        pose.rotate(rotation);
        List<float[]> faces = new java.util.ArrayList<>(); // corners, uv, sprite's place in names, tint
        List<String> names = new java.util.ArrayList<>();
        for (var each : BridgeBlockRenders.drawState(state, pose, cameraAngle)) {
            var op = each.getAsJsonObject();
            if (!"quads".equals(op.get("t").getAsString())) {
                continue;
            }
            var v = op.getAsJsonArray("v");
            for (int i = 0; i + 16 <= v.size(); i += 16) {
                float[] face = new float[18];
                for (int k = 0; k < 16; k++) {
                    face[k] = v.get(i + k).getAsFloat();
                }
                face[16] = names.size();
                face[17] = Float.intBitsToFloat(op.get("tint").getAsInt());
                faces.add(face);
            }
            names.add(op.get("sprite").getAsString());
        }
        faces.sort(java.util.Comparator.comparingDouble(f -> f[2] + f[5] + f[8] + f[11]));
        enableScissor(x0, y0, x1, y1);
        for (float[] f : faces) {
            float u0 = f[12] / 16;
            float v0 = f[13] / 16;
            float u1 = f[14] / 16;
            float v1 = f[15] / 16;
            draw.face(names.get((int) f[16]), java.util.Arrays.copyOf(f, 12), new float[] {u0, v0, u0, v1, u1, v1, u1, v0}, 0xFF000000 | Float.floatToRawIntBits(f[17]));
        }
        disableScissor();
    }

    // --- items ---

    @Override
    public void item(ItemStack stack, int x, int y) {
        draw.item(stack, x, y);
    }

    @Override
    public void item(ItemStack stack, int x, int y, int seed) {
        draw.item(stack, x, y);
    }

    @Override
    public void item(net.minecraft.world.entity.LivingEntity owner, ItemStack stack, int x, int y, int seed) {
        draw.item(stack, x, y);
    }

    @Override
    public void fakeItem(ItemStack stack, int x, int y) {
        draw.item(stack, x, y);
    }

    @Override
    public void fakeItem(ItemStack stack, int x, int y, int seed) {
        draw.item(stack, x, y);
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

    @Override
    public void setTooltipForNextFrame(Component text, int x, int y) {
        draw.tip(List.of(BridgeText.of(text.getVisualOrderText())), x, y);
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
        draw.tip(lines.stream().map(BridgeText::of).toList(), x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<? extends FormattedCharSequence> lines, int x, int y) {
        draw.tip(lines.stream().map(l -> BridgeText.of((FormattedCharSequence) l)).toList(), x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<? extends FormattedCharSequence> lines, int x, int y,
            Identifier background) {
        setTooltipForNextFrame(font, lines, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<Component> lines, Optional<TooltipComponent> image, int x, int y) {
        draw.tip(lines.stream().map(l -> BridgeText.of(l.getVisualOrderText())).toList(), x, y);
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
        draw.tip(lines.stream().map(BridgeText::of).toList(), x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<FormattedCharSequence> lines,
            net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipPositioner positioner, int x, int y,
            boolean focused) {
        draw.tip(lines.stream().map(BridgeText::of).toList(), x, y);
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
