package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.data.AnimationMetadataSection;

/** The atlas' pictures as files of Horizon's, where the mods draw some in code. */
final class Sprites {
    static final String WHITE = "block/copperbrew/" + Pictures.VERSION + "/white";
    private final Map<String, String> pictures = new HashMap<>();
    private final Export export;

    Sprites(Export export) {
        this.export = export;
    }

    static String safe(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_./-]", "_");
    }

    static byte[] png(BufferedImage image) {
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        try {
            javax.imageio.ImageIO.write(image, "png", png);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return png.toByteArray();
    }

    /** The picture's name in Horizon: one of a block's or an item's. */
    static String name(TextureAtlasSprite sprite, String atlas) {
        String name = sprite.getIconName();
        return Export.namespace() + ":" + atlas + "/copperbrew/" + Pictures.VERSION + "/" + safe(name.indexOf(':') < 0 ? "minecraft/" + name : name.replace(':', '/'));
    }

    /** The picture's name in Horizon, where it is written as a file with every frame it has. */
    String picture(TextureAtlasSprite sprite, String atlas) {
        return pictures.computeIfAbsent(atlas + " " + sprite.getIconName(), k -> {
            String named = name(sprite, atlas);
            String ns = Export.namespace();
            String path = named.substring(ns.length() + 1);
            int width = sprite.getIconWidth();
            int height = sprite.getIconHeight();
            int frames = Math.max(1, sprite.getFrameCount());
            BufferedImage image = new BufferedImage(width, height * frames, BufferedImage.TYPE_INT_ARGB);
            for (int i = 0; i < frames && sprite.getFrameCount() > 0; i++) {
                image.setRGB(0, i * height, width, height, sprite.getFrameTextureData(i)[0], 0, width);
            }
            export.file("assets/" + ns + "/textures/" + path + ".png", png(image));
            if (frames > 1) {
                JsonObject animation = new JsonObject();
                animation.addProperty("width", width);
                animation.addProperty("height", height);
                AnimationMetadataSection told = sprite.animationMetadata;
                if (told != null) {
                    animation.addProperty("frametime", Math.max(1, told.getFrameTime()));
                    animation.addProperty("interpolate", Pictures.smooth(told));
                    if (told.getFrameCount() > 0) {
                        JsonArray order = new JsonArray();
                        for (int i = 0; i < told.getFrameCount(); i++) {
                            JsonObject frame = new JsonObject();
                            frame.addProperty("index", told.getFrameIndex(i));
                            frame.addProperty("time", Math.max(1, told.getFrameTimeSingle(i)));
                            order.add(frame);
                        }
                        animation.add("frames", order);
                    }
                }
                JsonObject meta = new JsonObject();
                meta.add("animation", animation);
                export.file("assets/" + ns + "/textures/" + path + ".png.mcmeta", meta);
            }
            return ns + ":" + path;
        });
    }
}
