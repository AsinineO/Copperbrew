package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.ModelBiped;
import net.minecraft.client.model.ModelRenderer;
import net.minecraft.entity.monster.EntityZombie;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;

/** How the mods' armour looks worn: its pictures on the usual shape, or its mod's own shape by the body's parts. */
final class Worn {
    private static EntityZombie wearer;

    private Worn() {
    }

    /** {@code {"slot", "layers": [{"texture", "undyed"?}]}} or {@code {"slot", "parts": {"head": ops, ...}}}; null where its picture is not known. */
    static JsonObject of(ItemArmor armor, ItemStack stack) {
        try {
            if (wearer == null) {
                wearer = new EntityZombie(BridgeServer.world(0));
            }
            net.minecraft.inventory.EntityEquipmentSlot slot = armor.armorType;
            ResourceLocation texture = texture(stack, slot, null);
            // -1 where it has no colour of its own.
            int colour = armor.getColor(stack);
            ResourceLocation over = colour == -1 ? null : texture(stack, slot, "overlay");
            JsonObject out = new JsonObject();
            out.addProperty("slot", slot.getName());
            ModelBiped usual = new ModelBiped(1);
            ModelBiped shape = net.minecraftforge.client.ForgeHooksClient.getArmorModel(wearer, stack, slot, usual);
            if (shape != usual && shape != null) {
                JsonObject parts = new JsonObject();
                parts(shape, slot).forEach((name, part) -> {
                    if (part != null) {
                        part.setRotationPoint(0, 0, 0);
                        part.rotateAngleX = part.rotateAngleY = part.rotateAngleZ = 0;
                        part.showModel = true;
                        add(parts, name, texture, colour, over, () -> part.render(1 / 16f));
                    }
                });
                if (parts.size() == 0) { // it draws parts of its own; standing still they are where they are on the body
                    add(parts, slot == net.minecraft.inventory.EntityEquipmentSlot.HEAD ? "head" : "body", texture, colour, over, () -> shape.render(wearer, 0, 0, 0, 0, 0, 1 / 16f));
                }
                if (parts.size() > 0) {
                    out.add("parts", parts);
                    return out;
                }
            }
            JsonArray layers = new JsonArray();
            layers.add(layer(texture, colour));
            if (over != null) {
                layers.add(layer(over, -1));
            }
            out.add("layers", layers);
            return out;
        } catch (RuntimeException | LinkageError e) {
            Bridge.once("worn " + stack, e);
            return null;
        }
    }

    private static ResourceLocation texture(ItemStack stack, net.minecraft.inventory.EntityEquipmentSlot slot, String type) {
        return new net.minecraft.client.renderer.entity.layers.LayerBipedArmor(null).getArmorResource(wearer, stack, slot, type);
    }

    private static JsonObject layer(ResourceLocation texture, int undyed) {
        JsonObject out = new JsonObject();
        out.addProperty("texture", Pictures.named(texture));
        if (undyed != -1) {
            out.addProperty("undyed", 0xFF000000 | undyed);
        }
        return out;
    }

    private static void add(JsonObject parts, String name, ResourceLocation texture, int colour, ResourceLocation over, Runnable draw) {
        JsonArray ops = Drawing.world(() -> {
            var textures = Minecraft.getMinecraft().renderEngine;
            textures.bindTexture(texture);
            if (colour == -1) {
                org.lwjgl.opengl.GL11.glColor4f(1, 1, 1, 1);
            } else {
                org.lwjgl.opengl.GL11.glColor4f((colour >> 16 & 255) / 255f, (colour >> 8 & 255) / 255f, (colour & 255) / 255f, 1);
            }
            draw.run();
            if (over != null) {
                org.lwjgl.opengl.GL11.glColor4f(1, 1, 1, 1);
                textures.bindTexture(over);
                draw.run();
            }
        });
        if (ops.size() > 0) {
            parts.add(name, Faces.pack(ops));
        }
    }

    /** The parts a slot's armour shows. */
    private static Map<String, ModelRenderer> parts(ModelBiped shape, net.minecraft.inventory.EntityEquipmentSlot slot) {
        Map<String, ModelRenderer> parts = new LinkedHashMap<>();
        if (slot == net.minecraft.inventory.EntityEquipmentSlot.HEAD) {
            parts.put("head", shape.bipedHead);
            parts.put("hat", shape.bipedHeadwear);
        }
        if (slot == net.minecraft.inventory.EntityEquipmentSlot.CHEST || slot == net.minecraft.inventory.EntityEquipmentSlot.LEGS) {
            parts.put("body", shape.bipedBody);
        }
        if (slot == net.minecraft.inventory.EntityEquipmentSlot.CHEST) {
            parts.put("right_arm", shape.bipedRightArm);
            parts.put("left_arm", shape.bipedLeftArm);
        }
        if (slot == net.minecraft.inventory.EntityEquipmentSlot.LEGS || slot == net.minecraft.inventory.EntityEquipmentSlot.FEET) {
            parts.put("right_leg", shape.bipedRightLeg);
            parts.put("left_leg", shape.bipedLeftLeg);
        }
        return parts;
    }
}
