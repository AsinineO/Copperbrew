package dev.copperbrew.old.game;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.RenderItem;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms.TransformType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.opengl.GL11;

/** This game's pictures by the names Horizon has them under, and the parts of it that draw text and items. */
final class Pictures {
    private Pictures() {
    }

    private static final class Font extends FontRenderer {
        Font(Minecraft minecraft, ResourceLocation letters) {
            super(minecraft.gameSettings, letters, minecraft.renderEngine, false);
        }

        @Override
        public int drawString(String text, float x, float y, int colour, boolean shadow) {
            if (text == null || !Drawing.write(text, x, y, colour, shadow)) {
                return super.drawString(text, x, y, colour, shadow);
            }
            return (int) x + getStringWidth(text) + (shadow ? 1 : 0);
        }
    }

    /** The renderer there was: the game's, or a mod's around it. */
    static RenderItem usual;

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
                float[] at = Drawing.pose();
                for (int i = 0; i < 3; i++) {
                    at[12 + i] += at[i] * x + at[4 + i] * y;
                }
                Drawing.item(Names.shown(stack), stack.getCount(), stack.hasTagCompound() || stack.isItemDamaged() ? Names.write(stack).toString() : null, null, at);
            }
        }

        @Override
        public void renderItem(ItemStack stack, TransformType display) {
            if (!Gl.recording()) {
                super.renderItem(stack, display);
            } else if (!stack.isEmpty() && !Drawing.flat) {
                Drawing.item(Names.shown(stack), stack.getCount(), Names.write(stack).toString(), Models.place(display), Drawing.pose());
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
                // Asked for: a mod's renderer around the game's (CodeChickenLib's) has an empty one of its own.
                f.set(items, f.getType() == net.minecraft.client.renderer.ItemModelMesher.class ? minecraft.renderItem.getItemModelMesher() : f.get(minecraft.renderItem));
            }
        }
        usual = minecraft.renderItem;
        minecraft.renderItem = items;
    }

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
            Minecraft.getMinecraft().renderEngine.mapTextureObjects.forEach((name, texture) -> {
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

    /** A texture's name as Horizon has it: this version's pictures are kept apart from the other versions'. */
    static String named(ResourceLocation texture) {
        String path = texture.getPath().toLowerCase(java.util.Locale.ROOT);
        path = path.startsWith("textures/") ? path.substring("textures/".length()) : path;
        path = path.endsWith(".png") ? path.substring(0, path.length() - 4) : path;
        path = texture.getNamespace() + "/" + path;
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
            if (!from.equals(TextureMap.LOCATION_BLOCKS_TEXTURE)) {
                name = named(from);
                return true;
            }
            sprite = sprite(u / count, w / count);
            if (sprite == null) {
                return false;
            }
            name = Sprites.name(sprite, "block");
            for (int i = 0; i < count; i++) {
                uv[i * 2] = (uv[i * 2] - sprite.getMinU()) / (sprite.getMaxU() - sprite.getMinU());
                uv[i * 2 + 1] = (uv[i * 2 + 1] - sprite.getMinV()) / (sprite.getMaxV() - sprite.getMinV());
            }
            return true;
        }
    }

    static final String VERSION = "1.12.2";

    static void reset() {
        net.minecraft.client.renderer.GlStateManager.bindTexture(0);
        net.minecraft.client.renderer.GlStateManager.color(1, 1, 1, 1);
    }

    // --- what the shared parts ask of this game ---

    static boolean smooth(net.minecraft.client.resources.data.AnimationMetadataSection animation) {
        return animation.isInterpolate();
    }

    static void close(Minecraft minecraft) {
        minecraft.player.closeScreen();
    }

    /** The screen reads the mouse's or the keyboard's latest event. */
    static void heard(net.minecraft.client.gui.GuiScreen screen, boolean mouse) throws java.io.IOException {
        var bus = net.minecraftforge.common.MinecraftForge.EVENT_BUS;
        if (mouse && !bus.post(new net.minecraftforge.client.event.GuiScreenEvent.MouseInputEvent.Pre(screen))) {
            screen.handleMouseInput();
            if (screen == Minecraft.getMinecraft().currentScreen) {
                bus.post(new net.minecraftforge.client.event.GuiScreenEvent.MouseInputEvent.Post(screen));
            }
        } else if (!mouse && !bus.post(new net.minecraftforge.client.event.GuiScreenEvent.KeyboardInputEvent.Pre(screen))) {
            screen.handleKeyboardInput();
            if (screen == Minecraft.getMinecraft().currentScreen) {
                bus.post(new net.minecraftforge.client.event.GuiScreenEvent.KeyboardInputEvent.Post(screen));
            }
        }
    }
}
