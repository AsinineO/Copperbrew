package dev.copperbrew.fabric.game;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.sprite.AtlasManager;
import net.minecraft.client.resources.model.sprite.SpriteId;
import net.minecraft.resources.Identifier;

/**
 * The client's texture atlases, as mods' screens reach for them ({@code Minecraft.getAtlasManager()}):
 * nothing is stitched or uploaded. Each sprite is a stand-in that knows its atlas, its texture's
 * name and size; {@link BridgeGraphics} draws one as a plain draw of that texture, which Horizon
 * draws from the same resource packs.
 */
final class BridgeAtlas {
    private BridgeAtlas() {
    }

    private static final Map<Identifier, StandInAtlas> ATLASES = new ConcurrentHashMap<>();
    private static final Map<String, TextureAtlasSprite> SPRITES = new ConcurrentHashMap<>();
    private static StandInAtlasManager manager;

    static synchronized AtlasManager manager() throws ReflectiveOperationException {
        if (manager == null) {
            manager = Allocate.instance(StandInAtlasManager.class);
        }
        return manager;
    }

    static TextureAtlas atlas(Identifier location) {
        return ATLASES.computeIfAbsent(location, l -> {
            try {
                StandInAtlas atlas = Allocate.instance(StandInAtlas.class);
                set(TextureAtlas.class, atlas, "location", l);
                return atlas;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    static TextureAtlasSprite sprite(Identifier atlas, Identifier name) {
        return SPRITES.computeIfAbsent(atlas + "|" + name, k -> {
            try {
                int[] size = size(name);
                SpriteContents contents = Allocate.instance(SpriteContents.class);
                set(SpriteContents.class, contents, "name", name);
                set(SpriteContents.class, contents, "width", size[0]);
                set(SpriteContents.class, contents, "height", size[1]);
                TextureAtlasSprite sprite = Allocate.instance(TextureAtlasSprite.class);
                set(TextureAtlasSprite.class, sprite, "atlasLocation", atlas);
                set(TextureAtlasSprite.class, sprite, "contents", contents);
                set(TextureAtlasSprite.class, sprite, "u0", 0f);
                set(TextureAtlasSprite.class, sprite, "u1", 1f);
                set(TextureAtlasSprite.class, sprite, "v0", 0f);
                set(TextureAtlasSprite.class, sprite, "v1", 1f);
                return sprite;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** The texture's frame size (width, height) and its whole height, from its PNG header; 16 by 16 if unread. */
    static int[] size(Identifier name) {
        // Screens ask every frame: each texture's header is read once.
        return SIZES.computeIfAbsent(name, BridgeAtlas::readSize);
    }

    private static final java.util.Map<Identifier, int[]> SIZES = new java.util.concurrent.ConcurrentHashMap<>();
    /** The game's assets, indexed once. */
    private static BridgeResources assets;

    private static synchronized BridgeResources assets() {
        if (assets == null) {
            assets = new BridgeResources("assets");
        }
        return assets;
    }

    private static int[] readSize(Identifier name) {
        Identifier file = Identifier.fromNamespaceAndPath(name.getNamespace(), "textures/" + name.getPath() + ".png");
        try {
            var resource = assets().getResource(file);
            if (resource.isPresent()) {
                try (InputStream in = resource.get().open()) {
                    byte[] head = in.readNBytes(24);
                    if (head.length == 24) {
                        int w = ((head[16] & 0xFF) << 24) | ((head[17] & 0xFF) << 16) | ((head[18] & 0xFF) << 8) | (head[19] & 0xFF);
                        int h = ((head[20] & 0xFF) << 24) | ((head[21] & 0xFF) << 16) | ((head[22] & 0xFF) << 8) | (head[23] & 0xFF);
                        // An animation strip: frames as wide as the texture, stacked.
                        return new int[] {w, h > w && h % w == 0 ? w : h, h};
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // Unread: the usual size.
        }
        return new int[] {16, 16, 16};
    }

    private static void set(Class<?> owner, Object target, String name, Object value) throws ReflectiveOperationException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    static class StandInAtlasManager extends AtlasManager {
        @SuppressWarnings("unused")
        private StandInAtlasManager() {
            super(null, 0);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public TextureAtlas getAtlasOrThrow(Identifier location) {
            return atlas(location);
        }

        @Override
        public TextureAtlasSprite get(SpriteId id) {
            return sprite(id.atlasLocation(), id.texture());
        }
    }

    static class StandInAtlas extends TextureAtlas {
        @SuppressWarnings("unused")
        private StandInAtlas() {
            super(null);
            throw new AssertionError("allocated, never constructed");
        }

        @Override
        public TextureAtlasSprite getSprite(Identifier name) {
            return sprite(location(), name);
        }

        @Override
        public TextureAtlasSprite missingSprite() {
            return sprite(location(), Identifier.withDefaultNamespace("missingno"));
        }

    }
}
