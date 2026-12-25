package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.block.Block;
import net.minecraft.block.properties.IProperty;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms.TransformType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.client.resources.data.AnimationMetadataSection;
import net.minecraft.init.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.ColorizerFoliage;
import net.minecraft.world.ColorizerGrass;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.common.model.TRSRTransformation;

/**
 * The mods' models as this game bakes them, whatever made them: their faces, and the pictures on those
 * (which mods also draw in code), written out for Horizon.
 */
final class Models {
    private final Export export;
    private final JsonArray models = new JsonArray();
    private final Map<JsonObject, Integer> known = new HashMap<>();
    private final Map<String, String> pictures = new HashMap<>();
    private final Minecraft minecraft = Minecraft.getMinecraft();
    private final IBakedModel missing = minecraft.getRenderItem().getItemModelMesher().getModelManager().getMissingModel();
    final JsonObject tints = new JsonObject();

    Models(Export export) {
        this.export = export;
    }

    JsonObject describe() {
        JsonObject blocks = new JsonObject();
        for (Block block : Block.REGISTRY) {
            if (!Names.vanilla(block.getRegistryName())) {
                try {
                    blocks.add(block.getRegistryName().toString(), block(block));
                } catch (RuntimeException | LinkageError e) {
                    export.warn("block " + block.getRegistryName() + ": its model was not baked", e);
                }
            }
        }
        JsonObject items = new JsonObject();
        for (Item item : Item.REGISTRY) {
            if (!Names.vanilla(item.getRegistryName())) {
                Names.ids(item).forEach((damage, id) -> {
                    try {
                        JsonObject drawn = item(id, new ItemStack(item, 1, damage));
                        if (drawn != null) {
                            items.add(id, drawn);
                        }
                    } catch (RuntimeException | LinkageError e) {
                        export.warn("item " + id + ": its model was not baked", e);
                    }
                });
            }
        }
        // What the mods' renderers draw with is known only when they do: every picture is there for them.
        minecraft.getTextureMapBlocks().mapUploadedSprites.values().forEach(sprite -> picture(sprite, "block"));
        BufferedImage white = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < 256; i++) {
            white.setRGB(i & 15, i >> 4, -1);
        }
        export.file("assets/" + Export.namespace() + "/textures/" + Drawing.WHITE + ".png", png(white));
        JsonObject out = new JsonObject();
        out.add("models", models);
        out.add("blocks", blocks);
        out.add("items", items);
        return out;
    }

    // --- blocks ---

    private JsonObject block(Block block) {
        BridgeWorld world = BridgeServer.world(0);
        JsonObject out = new JsonObject();
        List<IProperty<?>> properties = Export.properties(block);
        int tinted = -1;
        for (IBlockState state : block.getBlockState().getValidStates()) {
            IBakedModel model = minecraft.getBlockRendererDispatcher().getModelForState(state);
            Faces faces = new Faces("block");
            world.setBlockState(Export.AT, state, 0);
            try {
                IBlockState full = block.getExtendedState(state, world, Export.AT);
                for (BlockRenderLayer layer : BlockRenderLayer.values()) {
                    if (model != missing && block.canRenderInLayer(state, layer)) {
                        ForgeHooksClient.setRenderLayer(layer);
                        model.getQuads(full, null, 0).forEach(quad -> faces.add(quad, null, quad.getTintIndex()));
                        for (EnumFacing side : EnumFacing.values()) {
                            model.getQuads(full, side, 0).forEach(quad -> faces.add(quad, side, quad.getTintIndex()));
                        }
                    }
                }
            } finally {
                ForgeHooksClient.setRenderLayer(null);
                world.removeTileEntity(Export.AT);
                world.setBlockState(Export.AT, Blocks.AIR.getDefaultState(), 0);
            }
            tinted = Math.max(tinted, faces.tint);
            TextureAtlasSprite particle = model == missing ? minecraft.getTextureMapBlocks().getMissingSprite() : model.getParticleTexture();
            out.addProperty(Export.key(state, properties, true), model(faces, particle, model.isAmbientOcclusion(), new JsonObject()));
        }
        if (tinted >= 0) {
            tints.add(block.getRegistryName().toString(), tints(block, tinted));
        }
        return out;
    }

    private JsonArray tints(Block block, int most) {
        JsonArray out = new JsonArray();
        for (int i = 0; i <= most; i++) {
            JsonObject layer = new JsonObject();
            int colour = minecraft.getBlockColors().colorMultiplier(block.getDefaultState(), null, null, i);
            // Without a world vanilla's kinds answer the plain colours of grass and leaves.
            if (colour == ColorizerGrass.getGrassColor(0.5, 1)) {
                layer.addProperty("vanilla", "Grass");
            } else if (colour == ColorizerFoliage.getFoliageColorBasic()) {
                layer.addProperty("vanilla", "Foliage");
            } else {
                layer.addProperty("constant", colour | 0xFF000000);
            }
            out.add(layer);
        }
        return out;
    }

    // --- items ---

    private JsonObject item(String id, ItemStack stack) {
        IBakedModel model = minecraft.getRenderItem().getItemModelMesher().getItemModel(stack);
        model = model.getOverrides().handleItemState(model, stack, null, null);
        if (model == missing || model.isBuiltInRenderer()) {
            return null;
        }
        List<BakedQuad> quads = new ArrayList<>(model.getQuads(null, null, 0));
        for (EnumFacing side : EnumFacing.values()) {
            quads.addAll(model.getQuads(null, side, 0));
        }
        if (quads.isEmpty()) {
            return null;
        }
        JsonObject display = display(model);
        if (!model.isGui3d() && flat(id, stack, quads, display)) {
            return null;
        }
        Faces faces = new Faces("block");
        quads.forEach(quad -> faces.add(quad, null, quad.getTintIndex()));
        JsonObject extra = new JsonObject();
        extra.add("display", display);
        extra.addProperty("gui_light", model.isGui3d() ? "side" : "front");
        JsonObject out = new JsonObject();
        out.addProperty("model", model(faces, model.getParticleTexture(), true, extra));
        out.add("tints", colours(stack, faces.tint));
        return out;
    }

    private JsonArray colours(ItemStack stack, int most) {
        JsonArray out = new JsonArray();
        for (int i = 0; i <= most; i++) {
            out.add(minecraft.getItemColors().colorMultiplier(stack, i) | 0xFF000000);
        }
        return out;
    }

    /** A flat item's pictures, one over the other, as 26.3's own flat items are written; false when it is not one. */
    private boolean flat(String id, ItemStack stack, List<BakedQuad> quads, JsonObject display) {
        Map<TextureAtlasSprite, Integer> layers = new LinkedHashMap<>();
        for (BakedQuad quad : quads) {
            layers.putIfAbsent(Drawing.sprite(quad), quad.getTintIndex());
        }
        if (layers.size() > 5) {
            return false;
        }
        String ns = id.substring(0, id.indexOf(':'));
        String path = "item/copperbrew/" + id.substring(ns.length() + 1);
        JsonObject textures = new JsonObject();
        JsonArray tints = new JsonArray();
        for (Map.Entry<TextureAtlasSprite, Integer> layer : layers.entrySet()) {
            textures.addProperty("layer" + tints.size(), picture(layer.getKey(), "item"));
            JsonObject tint = new JsonObject();
            tint.addProperty("type", "minecraft:constant");
            tint.addProperty("value", layer.getValue() < 0 ? -1 : minecraft.getItemColors().colorMultiplier(stack, layer.getValue()) | 0xFF000000);
            tints.add(tint);
        }
        JsonObject model = new JsonObject();
        model.addProperty("parent", "minecraft:item/generated");
        model.add("textures", textures);
        model.add("display", display);
        export.file("assets/" + ns + "/models/" + path + ".json", model);
        JsonObject named = new JsonObject();
        named.addProperty("type", "minecraft:model");
        named.addProperty("model", ns + ":" + path);
        named.add("tints", tints);
        JsonObject definition = new JsonObject();
        definition.add("model", named);
        export.file("assets/" + ns + "/items/" + id.substring(ns.length() + 1) + ".json", definition);
        return true;
    }

    private static final Map<TransformType, String> PLACES = new java.util.EnumMap<>(Map.of(TransformType.GUI, "gui", TransformType.GROUND, "ground",
            TransformType.FIXED, "fixed", TransformType.HEAD, "head", TransformType.FIRST_PERSON_LEFT_HAND, "firstperson_lefthand",
            TransformType.FIRST_PERSON_RIGHT_HAND, "firstperson_righthand", TransformType.THIRD_PERSON_LEFT_HAND, "thirdperson_lefthand",
            TransformType.THIRD_PERSON_RIGHT_HAND, "thirdperson_righthand"));

    private JsonObject display(IBakedModel model) {
        JsonObject out = new JsonObject();
        PLACES.forEach((type, name) -> {
            javax.vecmath.Matrix4f matrix = model.handlePerspective(type).getRight();
            TRSRTransformation all = matrix == null ? TRSRTransformation.identity() : new TRSRTransformation(matrix);
            javax.vecmath.Vector3f turned = TRSRTransformation.toXYZDegrees(all.getLeftRot());
            JsonObject one = new JsonObject();
            one.add("rotation", vector(turned, 1));
            one.add("translation", vector(all.getTranslation(), 16)); // in pixels
            one.add("scale", vector(all.getScale(), 1));
            out.add(name, one);
        });
        return out;
    }

    private static JsonArray vector(javax.vecmath.Vector3f v, float by) {
        JsonArray out = new JsonArray();
        for (float part : new float[] {v.x, v.y, v.z}) {
            out.add(round(part * by));
        }
        return out;
    }

    // --- faces ---

    private static float round(float value) {
        return Math.round(value * 1e5f) / 1e5f;
    }

    /** A model's faces: {@code [texture, side or null, tint, shaded, 12 corner coordinates, 8 texture coordinates]}. */
    private final class Faces {
        final JsonObject textures = new JsonObject();
        final JsonArray quads = new JsonArray();
        final Map<String, String> keys = new HashMap<>();
        final String atlas;
        int tint = -1;

        Faces(String atlas) {
            this.atlas = atlas;
        }

        void add(BakedQuad quad, EnumFacing side, int tint) {
            TextureAtlasSprite sprite = Drawing.sprite(quad);
            String name = picture(sprite, atlas);
            String key = keys.computeIfAbsent(name, n -> "t" + keys.size());
            textures.addProperty(key, name);
            this.tint = Math.max(this.tint, tint);
            JsonArray face = new JsonArray();
            face.add(new JsonPrimitive(key));
            face.add(side == null ? JsonNull.INSTANCE : new JsonPrimitive(side.getName()));
            face.add(new JsonPrimitive(tint));
            face.add(new JsonPrimitive(quad.shouldApplyDiffuseLighting()));
            int[] data = quad.getVertexData();
            VertexFormat format = quad.getFormat();
            int size = format.getIntegerSize();
            for (int i = 0; i < 4; i++) {
                for (int j = 0; j < 3; j++) {
                    face.add(new JsonPrimitive(round(Float.intBitsToFloat(data[i * size + j]))));
                }
            }
            int uv = format.getUvOffsetById(0) / 4;
            for (int i = 0; i < 4; i++) {
                face.add(new JsonPrimitive(round((Float.intBitsToFloat(data[i * size + uv]) - sprite.getMinU()) / (sprite.getMaxU() - sprite.getMinU()))));
                face.add(new JsonPrimitive(round((Float.intBitsToFloat(data[i * size + uv + 1]) - sprite.getMinV()) / (sprite.getMaxV() - sprite.getMinV()))));
            }
            quads.add(face);
        }
    }

    /** The model's number in {@code models}; the same faces are kept once. */
    private int model(Faces faces, TextureAtlasSprite particle, boolean ambientOcclusion, JsonObject model) {
        faces.textures.addProperty("particle", picture(particle == null ? minecraft.getTextureMapBlocks().getMissingSprite() : particle, "block"));
        model.add("textures", faces.textures);
        model.addProperty("ambientocclusion", ambientOcclusion);
        model.add("quads", faces.quads);
        return known.computeIfAbsent(model, m -> {
            models.add(m);
            return models.size() - 1;
        });
    }

    // --- pictures ---

    private static byte[] png(BufferedImage image) {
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
        ResourceLocation id = new ResourceLocation(sprite.getIconName());
        return Export.namespace() + ":" + atlas + "/copperbrew/1.12.2/" + Export.SAFE.apply(id.getNamespace() + "/" + id.getPath());
    }

    static String place(TransformType type) {
        return PLACES.getOrDefault(type, "fixed");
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
                    animation.addProperty("interpolate", told.isInterpolate());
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
