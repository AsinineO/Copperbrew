package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderBlocks;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraftforge.client.IItemRenderer;
import net.minecraftforge.client.MinecraftForgeClient;
import org.lwjgl.opengl.GL11;

/** What the mods' blocks and items look like, by their own drawing code, written out for Horizon as models. The client's thread makes them. */
final class Models {
    private final Export export;
    private final Sprites sprites;
    private final JsonArray models = new JsonArray();
    private final Map<JsonObject, Integer> known = new HashMap<>();
    private final Minecraft minecraft = Minecraft.getMinecraft();
    final JsonObject tints = new JsonObject();

    Models(Export export) {
        this.export = export;
        sprites = new Sprites(export);
        Made.export = export;
    }

    JsonObject describe() {
        Look.check();
        Pictures.restore(false);
        Pictures.restore(true);
        JsonObject blocks = new JsonObject();
        for (Object one : Block.blockRegistry) {
            Block block = (Block) one;
            if (!Names.vanilla(block)) {
                try {
                    blocks.add(Names.name(block), block(block));
                } catch (RuntimeException | LinkageError e) {
                    export.warn("block " + Names.name(block) + ": its look was not read", e);
                }
            }
        }
        JsonObject items = new JsonObject();
        for (Object one : Item.itemRegistry) {
            Item item = (Item) one;
            if (!Names.vanilla(item)) {
                Names.ids(item).forEach((damage, id) -> {
                    try {
                        JsonObject drawn = item(id, new ItemStack(item, 1, damage));
                        if (drawn != null) {
                            items.add(id, drawn);
                        }
                    } catch (RuntimeException | LinkageError e) {
                        export.warn("item " + id + ": its look was not read", e);
                    }
                });
            }
        }
        // What the mods' renderers draw with is known only when they do: every picture is there for them.
        for (boolean of : new boolean[] {false, true}) {
            for (Object sprite : Pictures.map(of).mapUploadedSprites.values()) {
                sprites.picture((TextureAtlasSprite) sprite, of ? "item" : "block");
            }
        }
        BufferedImage white = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < 256; i++) {
            white.setRGB(i & 15, i >> 4, -1);
        }
        export.file("assets/" + Export.namespace() + "/textures/" + Sprites.WHITE + ".png", Sprites.png(white));
        JsonObject out = new JsonObject();
        out.add("models", models);
        out.add("blocks", blocks);
        out.add("items", items);
        return out;
    }

    // --- blocks ---

    private static final String[] SIDES = {"down", "up", "north", "south", "west", "east"};

    private JsonObject block(Block block) {
        BridgeWorld world = BridgeServer.world(0);
        JsonObject out = new JsonObject();
        List<Integer> colours = new ArrayList<>();
        JsonArray told = new JsonArray();
        for (int meta = 0; meta < 16; meta++) {
            Faces faces = new Faces();
            At at = Export.at;
            try {
                world.setBlock(at.x(), at.y(), at.z(), block, meta, 0);
                if (block.getRenderType() != -1 && !Client.drawnByState(block)) {
                    for (Look.Face face : Look.block(new RenderBlocks(world), block, at.x(), at.y(), at.z())) {
                        int tint = -1;
                        if (face.argb() != -1) {
                            tint = colours.indexOf(face.argb());
                            if (tint < 0) {
                                tint = colours.size();
                                colours.add(face.argb());
                                told.add(tint(face.argb(), world, at));
                            }
                        }
                        faces.add(sprites.picture(face.sprite(), "block"), face.side(), tint, face.corners());
                    }
                }
            } catch (RuntimeException | LinkageError e) {
                export.warn("the look of " + Names.name(block) + "/" + meta, e);
            } finally {
                Export.clear(world);
            }
            TextureAtlasSprite particle = null;
            try {
                particle = Pictures.sprite(false, block.getIcon(2, meta));
            } catch (RuntimeException | LinkageError e) {
                export.warn("the picture of " + Names.name(block) + "/" + meta, e);
            }
            out.addProperty(Names.meta(block) + "=" + meta, model(faces, particle, block.renderAsNormalBlock(), new JsonObject()));
        }
        if (told.size() > 0) {
            tints.add(Names.name(block), told);
        }
        return out;
    }

    private static boolean same(int a, int b) {
        for (int shift = 0; shift < 24; shift += 8) {
            if (Math.abs((a >> shift & 255) - (b >> shift & 255)) > 2) {
                return false;
            }
        }
        return true;
    }

    /** A colour a block has; that of the grass or the leaves where it stands is Horizon's to say. */
    private static JsonObject tint(int argb, BridgeWorld world, At at) {
        JsonObject out = new JsonObject();
        if (same(argb, BridgeWorld.biome().getBiomeGrassColor(at.x(), at.y(), at.z()))) {
            out.addProperty("vanilla", "Grass");
        } else if (same(argb, BridgeWorld.biome().getBiomeFoliageColor(at.x(), at.y(), at.z()))) {
            out.addProperty("vanilla", "Foliage");
        } else {
            out.addProperty("constant", argb);
        }
        return out;
    }

    // --- items ---

    private static final JsonElement SOLID = Names.json("{'gui':{'rotation':[30,225,0],'scale':[0.625,0.625,0.625]},'ground':{'translation':[0,3,0],'scale':[0.25,0.25,0.25]},"
            + "'fixed':{'scale':[0.5,0.5,0.5]},'thirdperson_righthand':{'rotation':[75,45,0],'translation':[0,2.5,0],'scale':[0.375,0.375,0.375]},"
            + "'thirdperson_lefthand':{'rotation':[75,45,0],'translation':[0,2.5,0],'scale':[0.375,0.375,0.375]},"
            + "'firstperson_righthand':{'rotation':[0,45,0],'scale':[0.4,0.4,0.4]},'firstperson_lefthand':{'rotation':[0,225,0],'scale':[0.4,0.4,0.4]}}");
    private static final JsonElement FLAT = Names.json("{'ground':{'translation':[0,2,0],'scale':[0.5,0.5,0.5]},'fixed':{'rotation':[0,180,0]},"
            + "'thirdperson_righthand':{'translation':[0,3,1],'scale':[0.55,0.55,0.55]},'thirdperson_lefthand':{'translation':[0,3,1],'scale':[0.55,0.55,0.55]},"
            + "'firstperson_righthand':{'rotation':[0,-90,25],'translation':[1.13,3.2,1.13],'scale':[0.68,0.68,0.68]},"
            + "'firstperson_lefthand':{'rotation':[0,-90,25],'translation':[1.13,3.2,1.13],'scale':[0.68,0.68,0.68]}}");

    private JsonObject item(String id, ItemStack stack) {
        Item item = stack.getItem();
        IItemRenderer own = MinecraftForgeClient.getItemRenderer(stack, IItemRenderer.ItemRenderType.INVENTORY);
        Block block = item instanceof ItemBlock ? Block.getBlockFromItem(item) : null;
        if (own == null && (block == null || item.getSpriteNumber() != 0 || !RenderBlocks.renderItemIn3d(block.getRenderType()))) {
            flat(id, stack);
            return null;
        }
        // Drawn as on a screen, where a block is turned to show three sides: Horizon's own models are turned so too.
        boolean solid = own == null || own.shouldUseRenderHelper(IItemRenderer.ItemRenderType.INVENTORY, stack, IItemRenderer.ItemRendererHelper.INVENTORY_BLOCK);
        Look.reset(); // what a failed one before it began
        JsonArray ops = Drawing.world(() -> {
            RenderBlocks renderer = new RenderBlocks();
            renderer.useInventoryTint = true;
            minecraft.renderEngine.bindTexture(item.getSpriteNumber() == 0 ? TextureMap.locationBlocksTexture : TextureMap.locationItemsTexture);
            if (solid) {
                GL11.glTranslatef(0.5f, 0.5f, 0.5f);
                GL11.glRotatef(90, 0, 1, 0); // 1.7.10 turns it by -90 and looks from the south west, 26.3 from the north east
            } else {
                GL11.glTranslatef(0, 1, 0);
                GL11.glScalef(1 / 16f, -1 / 16f, 1 / 16f);
            }
            if (own != null) {
                own.renderItem(IItemRenderer.ItemRenderType.INVENTORY, stack, renderer);
            } else {
                renderer.renderBlockAsItem(block, stack.getMetadata(), 1);
            }
        });
        Faces faces = new Faces();
        List<Integer> colours = new ArrayList<>();
        String first = null;
        for (JsonElement one : ops) {
            JsonObject op = one.getAsJsonObject();
            if (!op.get("t").getAsString().equals("quads")) {
                continue;
            }
            int colour = op.get("tint").getAsInt() | 0xFF000000;
            if (colour != -1 && !colours.contains(colour)) {
                colours.add(colour);
            }
            int tint = colours.indexOf(colour);
            String name = op.get("sprite").getAsString();
            first = first == null ? name : first;
            JsonArray v = op.getAsJsonArray("v");
            for (int at = 0; at + 16 <= v.size(); at += 16) {
                float[] corners = new float[20];
                for (int i = 0; i < 4; i++) {
                    for (int j = 0; j < 3; j++) {
                        corners[i * 5 + j] = v.get(at + i * 3 + j).getAsFloat();
                    }
                    corners[i * 5 + 3] = v.get(at + (i < 2 ? 12 : 14)).getAsFloat() / 16;
                    corners[i * 5 + 4] = v.get(at + (i == 0 || i == 3 ? 13 : 15)).getAsFloat() / 16;
                }
                faces.add(name, -1, tint, corners);
            }
        }
        if (first == null) {
            flat(id, stack);
            return null;
        }
        JsonObject extra = new JsonObject();
        extra.add("display", solid ? SOLID : FLAT);
        extra.addProperty("gui_light", solid ? "side" : "front");
        faces.textures.addProperty("particle", first);
        JsonObject out = new JsonObject();
        out.addProperty("model", model(faces, null, true, extra));
        JsonArray told = new JsonArray();
        colours.forEach(told::add);
        out.add("tints", told);
        return out;
    }

    /** A flat item's pictures, one over the other, as 26.3's own flat items are written. */
    private void flat(String id, ItemStack stack) {
        Item item = stack.getItem();
        boolean several = item.requiresMultipleRenderPasses();
        boolean ofItems = item.getSpriteNumber() == 1;
        JsonObject textures = new JsonObject();
        JsonArray tints = new JsonArray();
        for (int pass = 0; pass < (several ? Math.min(5, item.getRenderPasses(stack.getMetadata())) : 1); pass++) {
            var icon = several ? item.getIcon(stack, pass) : item.getIconIndex(stack);
            if (icon != null) {
                textures.addProperty("layer" + tints.size(), sprites.picture(Pictures.sprite(ofItems, icon), ofItems ? "item" : "block"));
                JsonObject tint = new JsonObject();
                tint.addProperty("type", "minecraft:constant");
                tint.addProperty("value", item.getColorFromItemStack(stack, pass) | 0xFF000000);
                tints.add(tint);
            }
        }
        if (tints.size() == 0) {
            return;
        }
        String ns = id.substring(0, id.indexOf(':'));
        String path = "item/copperbrew/" + id.substring(ns.length() + 1);
        JsonObject model = new JsonObject();
        model.addProperty("parent", item.isFull3D() ? "minecraft:item/handheld" : "minecraft:item/generated");
        model.add("textures", textures);
        export.file("assets/" + ns + "/models/" + path + ".json", model);
        JsonObject named = new JsonObject();
        named.addProperty("type", "minecraft:model");
        named.addProperty("model", ns + ":" + path);
        named.add("tints", tints);
        JsonObject definition = new JsonObject();
        definition.add("model", named);
        export.file("assets/" + ns + "/items/" + id.substring(ns.length() + 1) + ".json", definition);
    }

    // --- faces ---

    private static float round(float value) {
        return Math.round(value * 1e5f) / 1e5f;
    }

    /** A model's faces: {@code [texture, side or null, tint, shaded, 12 corner coordinates, 8 texture coordinates]}. */
    private static final class Faces {
        final JsonObject textures = new JsonObject();
        final JsonArray quads = new JsonArray();
        final Map<String, String> keys = new HashMap<>();

        void add(String name, int side, int tint, float[] corners) {
            String key = keys.computeIfAbsent(name, n -> "t" + keys.size());
            textures.addProperty(key, name);
            JsonArray face = new JsonArray();
            face.add(new JsonPrimitive(key));
            face.add(side < 0 ? JsonNull.INSTANCE : new JsonPrimitive(SIDES[side]));
            face.add(new JsonPrimitive(tint));
            face.add(new JsonPrimitive(true));
            for (int i = 0; i < 12; i++) {
                face.add(new JsonPrimitive(round(corners[i / 3 * 5 + i % 3])));
            }
            for (int i = 0; i < 8; i++) {
                face.add(new JsonPrimitive(round(corners[i / 2 * 5 + 3 + i % 2])));
            }
            quads.add(face);
        }
    }

    /** The model's number in {@code models}; the same faces are kept once. */
    private int model(Faces faces, TextureAtlasSprite particle, boolean ambientOcclusion, JsonObject model) {
        if (!faces.textures.has("particle")) {
            faces.textures.addProperty("particle", sprites.picture(particle == null ? Pictures.map(false).missingImage : particle, "block"));
        }
        model.add("textures", faces.textures);
        model.addProperty("ambientocclusion", ambientOcclusion);
        model.add("quads", faces.quads);
        return known.computeIfAbsent(model, m -> {
            models.add(m);
            return models.size() - 1;
        });
    }
}
