package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.PoseStack;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ItemStack;

/** How the mods' armour looks worn: its pictures on the usual shape, or its mod's own shape by the body's parts. */
final class Worn {
    private Worn() {
    }

    /** {@code {"slot", "layers": [{"texture", "undyed"?}]}} or {@code {"slot", "parts": {"head": ops, ...}}}; null for what is no armour. */
    static JsonObject of(net.minecraft.world.item.Item item) {
        if (!(item instanceof ArmorItem armor) || Minecraft.getInstance() == null) {
            return null;
        }
        ItemStack stack = new ItemStack(item);
        EquipmentSlot slot = armor.getEquipmentSlot();
        JsonObject out = new JsonObject();
        out.addProperty("slot", slot.getName());
        try {
            JsonArray layers = layers(armor, stack, slot);
            HumanoidModel<?> usual = usual();
            Object own = usual;
            try {
                own = shape(stack, slot, usual);
            } catch (RuntimeException | LinkageError e) {
                // shortcut: a shape that asks who wears it looks as usual armour, give it somebody when the export has a world
                OldModels.failed("the shape of " + stack, e);
            }
            if (own != usual && own instanceof HumanoidModel<?> shape && layers.size() > 0) {
                JsonObject parts = new JsonObject();
                parts(shape, slot).forEach((name, part) -> {
                    OldDraw draw = new OldDraw();
                    for (var layer : layers) {
                        var texture = layer.getAsJsonObject().get("texture").getAsString();
                        int colon = texture.indexOf(':');
                        var file = ResourceLocation.fromNamespaceAndPath(colon < 0 ? "minecraft" : texture.substring(0, colon), "textures/" + texture.substring(colon + 1) + ".png");
                        part.setPos(0, 0, 0);
                        part.xRot = part.yRot = part.zRot = 0;
                        part.visible = true;
                        part.render(new PoseStack(), draw.getBuffer(RenderType.armorCutoutNoCull(file)), 0xF000F0, OverlayTexture.NO_OVERLAY);
                    }
                    JsonArray ops = draw.ops();
                    if (ops.size() > 0) {
                        parts.add(name, Faces.pack(ops));
                    }
                });
                if (parts.size() > 0) {
                    out.add("parts", parts);
                    return out;
                }
            }
            out.add("layers", layers);
            return layers.size() > 0 ? out : null;
        } catch (RuntimeException | LinkageError e) {
            OldModels.failed("worn " + stack, e);
            return null;
        }
    }

    /** The parts a slot's armour shows. */
    private static Map<String, ModelPart> parts(HumanoidModel<?> shape, EquipmentSlot slot) {
        Map<String, ModelPart> parts = new LinkedHashMap<>();
        if (slot == EquipmentSlot.HEAD) {
            parts.put("head", shape.head);
            parts.put("hat", shape.hat);
        }
        if (slot == EquipmentSlot.CHEST || slot == EquipmentSlot.LEGS) {
            parts.put("body", shape.body);
        }
        if (slot == EquipmentSlot.CHEST) {
            parts.put("right_arm", shape.rightArm);
            parts.put("left_arm", shape.leftArm);
        }
        if (slot == EquipmentSlot.LEGS || slot == EquipmentSlot.FEET) {
            parts.put("right_leg", shape.rightLeg);
            parts.put("left_leg", shape.leftLeg);
        }
        return parts;
    }

    private static HumanoidModel<?> usual() {
        return new HumanoidModel<>(Minecraft.getInstance().getEntityModels().bakeLayer(ModelLayers.PLAYER_OUTER_ARMOR));
    }

    private static Object shape(ItemStack stack, EquipmentSlot slot, HumanoidModel<?> usual) {
        return net.neoforged.neoforge.client.ClientHooks.getArmorModel(null, stack, slot, usual);
    }

    private static JsonArray layers(ArmorItem armor, ItemStack stack, EquipmentSlot slot) {
        JsonArray out = new JsonArray();
        for (var layer : armor.getMaterial().value().layers()) {
            layer(out, net.neoforged.neoforge.client.ClientHooks.getArmorTexture(null, stack, layer, slot == EquipmentSlot.LEGS, slot), layer.dyeable() ? 0xFFA06540 : 0);
        }
        return out;
    }

    /** {@code undyed}: the colour of one that can be dyed and is not; 0 for one that cannot. */
    private static void layer(JsonArray out, ResourceLocation texture, int undyed) {
        JsonObject layer = new JsonObject();
        layer.addProperty("texture", OldDraw.sprite(texture));
        if (undyed != 0) {
            layer.addProperty("undyed", undyed);
        }
        out.add(layer);
    }
}
