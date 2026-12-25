package dev.copperbrew.fabric.game;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipPositioner;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.inventory.tooltip.TooltipComponent;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix3x2f;

/**
 * What a mod's screen draws in one frame through Minecraft 1.21.1's {@code GuiGraphics}, recorded
 * as {@link GuiOps} instead of drawn.
 *
 * <p>shortcut: what a screen draws without {@code GuiGraphics} (its own vertices, a turning block)
 * goes to the unseen window; read that window's picture back when a mod's screen needs it.
 */
public class BridgeGraphics extends GuiGraphics {
    final GuiOps draw;
    private final int width;
    private final int height;

    private BridgeGraphics(BridgeClient client, int width, int height) {
        this(client, width, height, new GuiOps[1]);
    }

    private BridgeGraphics(BridgeClient client, int width, int height, GuiOps[] made) {
        super(client.minecraft, new GuiModels(quads -> models(made[0], quads)));
        draw = made[0] = new GuiOps(this::flat);
        this.width = width;
        this.height = height;
    }

    static BridgeGraphics create(BridgeClient client, int width, int height, int mouseX, int mouseY) {
        return new BridgeGraphics(client, width, height);
    }

    /** Faces with depths, the nearest last. */
    private static void models(GuiOps draw, List<OldDraw.Quad> quads) {
        var resources = net.minecraft.client.Minecraft.getInstance().getResourceManager();
        java.util.Map<String, Boolean> files = new java.util.HashMap<>();
        quads.stream().filter(q -> files.computeIfAbsent(q.sprite(), s -> { // not a font's letters or a picture made by code
            int colon = s.indexOf(':');
            return resources.getResource(ResourceLocation.fromNamespaceAndPath(colon < 0 ? "minecraft" : s.substring(0, colon), "textures/" + s.substring(colon + 1) + ".png")).isPresent();
        })).sorted(java.util.Comparator.comparingDouble(q -> q.at()[2] + q.at()[5] + q.at()[8] + q.at()[11]))
                .forEach(q -> draw.face(q.sprite(), q.at(), q.uv(), q.color()));
    }

    /** The pose without its depth: Horizon draws a screen in the order of its ops. */
    private Matrix3x2f flat() {
        var m = pose().last().pose();
        return new Matrix3x2f(m.m00(), m.m01(), m.m10(), m.m11(), m.m30(), m.m31());
    }

    /** A colour with the one set for all drawing ({@link #setColor}, or a mod by RenderSystem itself). */
    private static int tinted(int color) {
        float[] all = RenderSystem.getShaderColor();
        int out = 0;
        for (int i = 0; i < 4; i++) { // red, green, blue, alpha
            int shift = i == 3 ? 24 : 16 - i * 8;
            out |= Math.round(Math.clamp((color >>> shift & 255) * all[i], 0f, 255f)) << shift;
        }
        return out;
    }

    // --- size, clips ---

    @Override
    public int guiWidth() {
        return width;
    }

    @Override
    public int guiHeight() {
        return height;
    }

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
    public void fill(RenderType type, int x0, int y0, int x1, int y1, int z, int color) {
        draw.fill(x0, y0, x1, y1, tinted(color));
    }

    @Override
    public void fillGradient(RenderType type, int x0, int y0, int x1, int y1, int top, int bottom, int z) {
        draw.gradient(x0, y0, x1, y1, tinted(top), tinted(bottom));
    }

    @Override
    public void fillRenderType(RenderType type, int x0, int y0, int x1, int y1, int z) {
        draw.fill(x0, y0, x1, y1, 0xFF000000);
    }

    // --- text ---

    private int string(Font font, FormattedCharSequence text, float x, float y, int color, boolean shadow) {
        // Minecraft 1.21.1 draws a colour with next to no alpha as a full one.
        draw.text(BridgeText.of(text), x, y, tinted((color & 0xFC000000) == 0 ? color | 0xFF000000 : color), shadow);
        return (int) x + font.width(text);
    }

    @Override
    public int drawString(Font font, String text, int x, int y, int color, boolean shadow) {
        return drawString(font, text, (float) x, (float) y, color, shadow);
    }

    public int drawString(Font font, String text, float x, float y, int color, boolean shadow) {
        return text == null ? 0 : string(font, FormattedCharSequence.forward(text, Style.EMPTY), x, y, color, shadow);
    }

    @Override
    public int drawString(Font font, FormattedCharSequence text, int x, int y, int color, boolean shadow) {
        return string(font, text, x, y, color, shadow);
    }

    public int drawString(Font font, FormattedCharSequence text, float x, float y, int color, boolean shadow) {
        return string(font, text, x, y, color, shadow);
    }

    // --- sprites and textures ---

    @Override
    public void blit(int x, int y, int z, int w, int h, TextureAtlasSprite sprite) {
        blit(x, y, z, w, h, sprite, 1, 1, 1, 1);
    }

    @Override
    public void blit(int x, int y, int z, int w, int h, TextureAtlasSprite sprite, float red, float green, float blue, float alpha) {
        int color = tinted(Math.round(alpha * 255) << 24 | Math.round(red * 255) << 16 | Math.round(green * 255) << 8 | Math.round(blue * 255));
        ResourceLocation name = sprite.contents().name();
        if (sprite.atlasLocation().getPath().contains("atlas/gui")) {
            draw.sprite(name, x, y, w, h, color);
            return;
        }
        int[] size = BridgeAtlas.size(name);
        draw.blit(name.withPath(p -> "textures/" + p + ".png"), x, y, 0, 0, w, h, size[0], size[1], size[0], size[2], color);
    }

    @Override
    public void blitSprite(ResourceLocation sprite, int x, int y, int z, int w, int h) {
        draw.sprite(sprite, x, y, w, h, tinted(-1));
    }

    @Override
    public void blitSprite(ResourceLocation sprite, int spriteW, int spriteH, int u, int v, int x, int y, int z, int w, int h) {
        draw.region(sprite, spriteW, spriteH, u, v, x, y, w, h, tinted(-1));
    }

    private void texture(ResourceLocation texture, int x, int y, int w, int h, float u, float v, int srcW, int srcH, int texW, int texH) {
        draw.blit(texture, x, y, u, v, w, h, srcW, srcH, texW, texH, tinted(-1));
    }

    @Override
    public void blit(ResourceLocation texture, int x, int y, int u, int v, int w, int h) {
        texture(texture, x, y, w, h, u, v, w, h, 256, 256);
    }

    @Override
    public void blit(ResourceLocation texture, int x, int y, int z, float u, float v, int w, int h, int texW, int texH) {
        texture(texture, x, y, w, h, u, v, w, h, texW, texH);
    }

    @Override
    public void blit(ResourceLocation texture, int x, int y, int w, int h, float u, float v, int srcW, int srcH, int texW, int texH) {
        texture(texture, x, y, w, h, u, v, srcW, srcH, texW, texH);
    }

    @Override
    public void blit(ResourceLocation texture, int x, int y, float u, float v, int w, int h, int texW, int texH) {
        texture(texture, x, y, w, h, u, v, w, h, texW, texH);
    }

    // --- items ---

    @Override
    public void renderItem(ItemStack stack, int x, int y) {
        draw.item(stack, x, y);
    }

    @Override
    public void renderItem(ItemStack stack, int x, int y, int seed) {
        draw.item(stack, x, y);
    }

    @Override
    public void renderItem(ItemStack stack, int x, int y, int seed, int z) {
        draw.item(stack, x, y);
    }

    @Override
    public void renderItem(LivingEntity owner, ItemStack stack, int x, int y, int seed) {
        draw.item(stack, x, y);
    }

    @Override
    public void renderFakeItem(ItemStack stack, int x, int y) {
        draw.item(stack, x, y);
    }

    @Override
    public void renderFakeItem(ItemStack stack, int x, int y, int seed) {
        draw.item(stack, x, y);
    }

    @Override
    public void renderItemDecorations(Font font, ItemStack stack, int x, int y, String count) {
        String shown = count != null ? count : stack.getCount() == 1 ? null : String.valueOf(stack.getCount());
        if (!stack.isEmpty() && shown != null) {
            drawString(font, shown, x + 19 - 2 - font.width(shown), y + 6 + 3, 0xFFFFFFFF, true);
        }
    }

    // --- tooltips ---

    private void lines(List<? extends FormattedText> lines, int x, int y) {
        draw.tip(lines.stream().map(l -> BridgeText.of(net.minecraft.locale.Language.getInstance().getVisualOrder(l))).toList(), x, y);
    }

    @Override
    public void renderTooltip(Font font, ItemStack stack, int x, int y) {
        lines(BridgePlayer.foreign(stack) != null ? List.of(BridgePlayer.foreignName(BridgePlayer.shownId(stack)))
                : net.minecraft.client.gui.screens.Screen.getTooltipFromItem(net.minecraft.client.Minecraft.getInstance(), stack), x, y);
    }

    public void renderTooltip(Font font, List<Component> lines, Optional<TooltipComponent> image, ItemStack stack, int x, int y) {
        lines(lines, x, y);
    }

    @Override
    public void renderTooltip(Font font, List<Component> lines, Optional<TooltipComponent> image, int x, int y) {
        lines(lines, x, y);
    }

    @Override
    public void renderTooltip(Font font, Component text, int x, int y) {
        lines(List.of(text), x, y);
    }

    @Override
    public void renderComponentTooltip(Font font, List<Component> lines, int x, int y) {
        lines(lines, x, y);
    }

    public void renderComponentTooltip(Font font, List<? extends FormattedText> lines, int x, int y, ItemStack stack) {
        lines(lines, x, y);
    }

    public void renderComponentTooltipFromElements(Font font, List<com.mojang.datafixers.util.Either<FormattedText, TooltipComponent>> elements,
            int x, int y, ItemStack stack) {
        lines(elements.stream().flatMap(e -> e.left().stream()).toList(), x, y);
    }

    @Override
    public void renderTooltip(Font font, List<? extends FormattedCharSequence> lines, int x, int y) {
        draw.tip(lines.stream().map(l -> BridgeText.of((FormattedCharSequence) l)).toList(), x, y);
    }

    @Override
    public void renderTooltip(Font font, List<FormattedCharSequence> lines, ClientTooltipPositioner positioner, int x, int y) {
        renderTooltip(font, lines, x, y);
    }
}
