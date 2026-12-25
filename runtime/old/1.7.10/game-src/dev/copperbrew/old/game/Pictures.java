package dev.copperbrew.old.game;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.entity.RenderItem;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.resources.data.AnimationMetadataSection;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.opengl.GL11;

/** This game's pictures by the names Horizon has them under, and the parts of it that draw text and items. */
public final class Pictures {
    static final String VERSION = "1.7.10";

    private Pictures() {
    }

    private static final class Font extends FontRenderer {
        Font(Minecraft minecraft, ResourceLocation letters) {
            super(minecraft.gameSettings, letters, minecraft.renderEngine, false);
        }

        @Override
        public int drawString(String text, int x, int y, int colour, boolean shadow) {
            if (text == null || !Drawing.write(text, x, y, colour, shadow)) {
                return super.drawString(text, x, y, colour, shadow);
            }
            return x + getStringWidth(text) + (shadow ? 1 : 0);
        }

        /** Text of several lines goes to the lines' own method there, not through drawString. */
        @Override
        public int renderString(String text, int x, int y, int colour, boolean shadow) {
            return text != null && Drawing.write(text, x, y, colour, shadow) ? x + getStringWidth(text) : super.renderString(text, x, y, colour, shadow);
        }
    }

    /** Stacks on screens go to Horizon as they are. */
    private static final class Stacks extends RenderItem {
        private static boolean put(ItemStack stack, int x, int y) {
            if (!Gl.recording() || !Drawing.flat || Names.empty(stack)) {
                return false;
            }
            float[] at = Drawing.pose();
            for (int i = 0; i < 3; i++) {
                at[12 + i] += at[i] * x + at[4 + i] * y;
            }
            Drawing.item(Names.shown(stack), stack.stackSize, stack.hasTagCompound() || stack.isItemDamaged() ? Snbt.write(Names.write(stack)) : null, null, at);
            return true;
        }

        @Override
        public void renderItemAndEffectIntoGUI(FontRenderer font, TextureManager textures, ItemStack stack, int x, int y) {
            if (stack != null && !put(stack, x, y)) {
                super.renderItemAndEffectIntoGUI(font, textures, stack, x, y);
            }
        }

        @Override
        public void renderItemIntoGUI(FontRenderer font, TextureManager textures, ItemStack stack, int x, int y, boolean effect) {
            if (!put(stack, x, y)) {
                super.renderItemIntoGUI(font, textures, stack, x, y, effect);
            }
        }

        /** A stack in the world, with its middle a little above the point it lies on. */
        @Override
        public void doRender(EntityItem entity, double x, double y, double z, float yaw, float delta) {
            ItemStack stack = entity.getEntityItem();
            if (!Gl.recording() || Drawing.flat || Names.empty(stack)) {
                super.doRender(entity, x, y, z, yaw, delta);
                return;
            }
            GL11.glPushMatrix();
            GL11.glTranslated(x, y + 0.125, z);
            Drawing.item(Names.shown(stack), stack.stackSize, Snbt.write(Names.write(stack)), "ground", Drawing.pose());
            GL11.glPopMatrix();
        }
    }

    static void install(Minecraft minecraft) {
        Font font = new Font(minecraft, new ResourceLocation("textures/font/ascii.png"));
        font.onResourceManagerReload(minecraft.getResourceManager());
        minecraft.fontRendererObj = font;
        RenderManager.instance.textRenderer = font;
        Stacks stacks = new Stacks();
        stacks.setRenderManager(RenderManager.instance);
        RenderItem.instance = stacks;
        net.minecraft.client.gui.GuiScreen.itemRender = stacks;
        RenderManager.instance.entityRenderMap.put(EntityItem.class, stacks);
        net.minecraft.client.gui.GuiIngame.itemRenderer = stacks;
    }

    private static final Map<Integer, ResourceLocation> TEXTURES = new HashMap<>();
    private static final Map<Integer, int[]> SIZES = new HashMap<>();

    /** Which picture has this number for OpenGL; null for one made by code. */
    @SuppressWarnings("unchecked")
    private static ResourceLocation texture(int id) {
        ResourceLocation known = TEXTURES.get(id);
        if (known == null && !TEXTURES.containsKey(id)) {
            ((Map<ResourceLocation, net.minecraft.client.renderer.texture.ITextureObject>) Minecraft.getMinecraft().renderEngine.mapTextureObjects)
                    .forEach((name, texture) -> {
                        if (texture instanceof net.minecraft.client.renderer.texture.SimpleTexture && !(texture instanceof net.minecraft.client.renderer.ThreadDownloadImageData)
                                || texture instanceof TextureMap) {
                            TEXTURES.put(texture.getGlTextureId(), name);
                        }
                    });
            known = TEXTURES.get(id);
            if (known == null && id != 0) {
                TEXTURES.put(id, null);
            }
        }
        return known;
    }

    static int[] size(int id) {
        return SIZES.computeIfAbsent(id, k -> {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
            return new int[] {Math.max(1, GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH)),
                Math.max(1, GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT))};
        });
    }

    /** One of this game's two atlases, with what lies where in it. */
    private static final class Atlas {
        private static final int CELL = 8;
        final TextureMap map;
        final TextureAtlasSprite[] cells;
        final int width;
        final int height;
        final int across;
        final int down;

        @SuppressWarnings("unchecked")
        Atlas(ResourceLocation name) {
            map = (TextureMap) Minecraft.getMinecraft().renderEngine.getTexture(name);
            int[] size = size(map.getGlTextureId()); // not from a sprite's corners: this game keeps them 0.01 pixel inside
            width = size[0];
            height = size[1];
            across = width / CELL + 1;
            down = height / CELL + 1;
            cells = new TextureAtlasSprite[across * down];
            for (TextureAtlasSprite sprite : ((Map<String, TextureAtlasSprite>) map.mapUploadedSprites).values()) {
                for (int y = sprite.getOriginY() / CELL; y * CELL < sprite.getOriginY() + sprite.getIconHeight() && y < down; y++) {
                    for (int x = sprite.getOriginX() / CELL; x * CELL < sprite.getOriginX() + sprite.getIconWidth() && x < across; x++) {
                        cells[y * across + x] = sprite;
                    }
                }
            }
        }

        TextureAtlasSprite at(float u, float v) {
            int x = (int) (u * width) / CELL;
            int y = (int) (v * height) / CELL;
            return x < 0 || y < 0 || x >= across || y >= down ? null : cells[y * across + x];
        }
    }

    private static final Map<ResourceLocation, Atlas> ATLASES = new HashMap<>();

    static TextureMap map(boolean items) {
        return ATLASES.computeIfAbsent(items ? TextureMap.locationItemsTexture : TextureMap.locationBlocksTexture, Atlas::new).map;
    }

    /** The sprite at a point of an atlas; the missing one's where there is none. */
    static TextureAtlasSprite sprite(boolean items, float u, float v) {
        TextureMap map = map(items);
        TextureAtlasSprite found = ATLASES.get(items ? TextureMap.locationItemsTexture : TextureMap.locationBlocksTexture).at(u, v);
        return found == null ? map.missingImage : found;
    }

    static TextureAtlasSprite sprite(boolean items, net.minecraft.util.IIcon icon) {
        return icon instanceof TextureAtlasSprite sprite ? sprite : icon == null ? map(items).missingImage
                : sprite(items, (icon.getMinU() + icon.getMaxU()) / 2, (icon.getMinV() + icon.getMaxV()) / 2);
    }

    /** This game lets go of the pictures it has sent to OpenGL: they are read back from there. */
    static void restore(boolean items) {
        TextureMap map = map(items);
        Atlas atlas = ATLASES.get(items ? TextureMap.locationItemsTexture : TextureMap.locationBlocksTexture);
        java.nio.IntBuffer pixels = org.lwjgl.BufferUtils.createIntBuffer(atlas.width * atlas.height);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, map.getGlTextureId());
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
        GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, org.lwjgl.opengl.GL12.GL_BGRA, org.lwjgl.opengl.GL12.GL_UNSIGNED_INT_8_8_8_8_REV, pixels);
        for (Object one : map.mapUploadedSprites.values()) {
            TextureAtlasSprite sprite = (TextureAtlasSprite) one;
            if (sprite.getFrameCount() == 0) {
                int[] own = new int[sprite.getIconWidth() * sprite.getIconHeight()];
                for (int y = 0; y < sprite.getIconHeight(); y++) {
                    for (int x = 0; x < sprite.getIconWidth(); x++) {
                        own[y * sprite.getIconWidth() + x] = pixels.get((sprite.getOriginY() + y) * atlas.width + sprite.getOriginX() + x);
                    }
                }
                sprite.framesTextureData = com.google.common.collect.Lists.newArrayList((Object) new int[][] {own});
            }
        }
    }

    /** A texture's name as Horizon has it: this version's pictures are kept apart from the other versions'. */
    private static String named(ResourceLocation texture) {
        String path = texture.getResourcePath().toLowerCase(java.util.Locale.ROOT);
        path = path.startsWith("textures/") ? path.substring("textures/".length()) : path;
        path = path.endsWith(".png") ? path.substring(0, path.length() - 4) : path;
        path = texture.getResourceDomain() + "/" + path;
        // Horizon keeps a menu's picture whole, whatever its size, where its folder is `gui` (scripts/legacy_layer.py puts it there).
        return Export.namespace() + ":" + (path.contains("/gui/") ? "gui/" : "") + "copperbrew/" + VERSION + "/" + Sprites.safe(path);
    }

    /** The faces' picture and its corners' places in it, 0 to 1; what is not a picture of its own is white. */
    static final class Picture {
        String name;
        TextureAtlasSprite sprite;
        final float[] uv = new float[32];

        boolean read(int count, float[] v, int texture) {
            ResourceLocation from = texture == 0 ? null : texture(texture);
            sprite = null;
            if (texture == 0) {
                name = Export.namespace() + ":" + Sprites.WHITE;
                Arrays.fill(uv, 0.5f);
                return true;
            }
            String made = from == null ? Made.name(texture) : null;
            if (from == null && made == null) {
                return false;
            }
            float u = 0;
            float w = 0;
            for (int i = 0; i < count; i++) {
                float q = v[i * Gl.SIZE + 10] == 0 ? 1 : v[i * Gl.SIZE + 10];
                u += uv[i * 2] = v[i * Gl.SIZE + 7] / q;
                w += uv[i * 2 + 1] = v[i * Gl.SIZE + 8] / q;
            }
            if (from == null) {
                name = made;
                return true;
            }
            boolean items = from.equals(TextureMap.locationItemsTexture);
            if (!items && !from.equals(TextureMap.locationBlocksTexture)) {
                name = named(from);
                return true;
            }
            sprite = ATLASES.computeIfAbsent(from, Atlas::new).at(u / count, w / count);
            if (sprite == null) {
                return false;
            }
            name = Sprites.name(sprite, items ? "item" : "block");
            for (int i = 0; i < count; i++) {
                uv[i * 2] = (uv[i * 2] - sprite.getMinU()) / (sprite.getMaxU() - sprite.getMinU());
                uv[i * 2 + 1] = (uv[i * 2 + 1] - sprite.getMinV()) / (sprite.getMaxV() - sprite.getMinV());
            }
            return true;
        }
    }

    static void reset() {
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL11.glColor4f(1, 1, 1, 1);
    }

    // --- what the shared parts ask of this game ---

    static boolean smooth(AnimationMetadataSection animation) {
        return false;
    }

    static void close(Minecraft minecraft) {
        minecraft.thePlayer.closeScreen();
    }

    /** The screen reads the mouse's or the keyboard's latest event. */
    static void heard(net.minecraft.client.gui.GuiScreen screen, boolean mouse) {
        if (mouse) {
            screen.handleMouseInput();
        } else {
            screen.handleKeyboardInput();
        }
    }

    /** The screen draws a tooltip itself here, with no event: {@code dev.copperbrew.tweak.Tips} has it ask this first. */
    @SuppressWarnings("unchecked")
    public static boolean tip(List<?> lines, int x, int y) {
        if (!Gl.recording() || lines.isEmpty()) {
            return false;
        }
        Gl.mark(new Drawing.Tip(new java.util.ArrayList<>((List<String>) lines), x, y));
        return true;
    }
}
