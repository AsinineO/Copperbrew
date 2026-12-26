package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.serialization.JsonOps;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.EntityModelSet;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.EquipmentClientInfo;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * How the mods' armour looks worn where their code decides it (NeoForge's client extensions of an
 * item): its pictures, or its own shape by the body's parts. What the equipment files say Horizon
 * draws by itself.
 */
final class Worn {
    private Worn() {
    }

    /** {@code {"slot", "layers": [{"texture"}]}} or {@code {"slot", "parts": {"head": ops, ...}}}; null where the files say it all. */
    static JsonObject of(Item item) {
        ItemStack stack = item.getDefaultInstance();
        var worn = stack.get(DataComponents.EQUIPPABLE);
        if (worn == null || worn.assetId().isEmpty() || !worn.slot().isArmor() || worn.slot() == EquipmentSlot.BODY) {
            return null;
        }
        Class<?> extensions;
        try {
            extensions = Class.forName("net.neoforged.neoforge.client.extensions.common.IClientItemExtensions");
        } catch (ClassNotFoundException e) {
            // shortcut: Fabric's armour renderers are not asked, add them when a mod's armour there looks wrong
            return null;
        }
        EquipmentSlot slot = worn.slot();
        try {
            Object own = extensions.getMethod("of", ItemStack.class).invoke(null, stack);
            if (own.getClass().getName().startsWith("net.neoforged.")) {
                return null;
            }
            BridgeModels.registerOnce();
            var type = slot == EquipmentSlot.LEGS ? EquipmentClientInfo.LayerType.HUMANOID_LEGGINGS : EquipmentClientInfo.LayerType.HUMANOID;
            Identifier asset = worn.assetId().get().identifier();
            EquipmentClientInfo info;
            try (var reader = new BridgeResources("assets").getResource(asset.withPath("equipment/" + asset.getPath() + ".json")).orElseThrow().openAsReader()) {
                info = EquipmentClientInfo.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseReader(reader)).getOrThrow();
            }
            var usual = new HumanoidModel<>(EntityModelSet.vanilla().bakeLayer(ModelLayers.PLAYER_ARMOR.get(slot)));
            Object model = extensions.getMethod("getHumanoidArmorModel", ItemStack.class, EquipmentClientInfo.LayerType.class, Model.class)
                    .invoke(own, stack, type, usual);
            boolean told = model == usual;
            JsonArray layers = new JsonArray();
            for (var layer : info.getLayers(type)) {
                Identifier usually = layer.getTextureLocation(type);
                var texture = (Identifier) extensions.getMethod("getArmorTexture", ItemStack.class, EquipmentClientInfo.LayerType.class,
                        EquipmentClientInfo.Layer.class, Identifier.class).invoke(own, stack, type, layer, usually);
                texture = texture == null ? usually : texture;
                told &= texture.equals(usually);
                int colour = (int) extensions.getMethod("getArmorLayerTintColor", ItemStack.class, EquipmentClientInfo.Layer.class, int.class, int.class)
                        .invoke(own, stack, layer, info.getLayers(type).indexOf(layer), net.minecraft.world.item.component.DyedItemColor.getOrDefault(stack, 0));
                if (colour == 0) {
                    continue; // shown once it is dyed
                }
                if (new BridgeResources("assets").getResource(texture).isEmpty()) {
                    continue; // a mod's word for nothing there
                }
                JsonObject one = new JsonObject();
                one.addProperty("texture", texture.getNamespace() + ":" + texture.getPath().replaceAll("^textures/|\\.png$", ""));
                if (colour != -1) {
                    one.addProperty("undyed", 0xFF000000 | colour);
                }
                layers.add(one);
            }
            if (told || layers.isEmpty()) {
                return null;
            }
            JsonObject out = new JsonObject();
            out.addProperty("slot", slot.getSerializedName());
            if (model != usual && model instanceof HumanoidModel<?> shape) {
                JsonObject parts = new JsonObject();
                parts(shape, slot).forEach((name, part) -> {
                    JsonArray ops = new JsonArray();
                    part.setPos(0, 0, 0);
                    part.xRot = part.yRot = part.zRot = 0;
                    part.visible = true;
                    for (var layer : layers) {
                        BridgeBlockRenders.faces(ops, layer.getAsJsonObject().get("texture").getAsString(), null,
                                to -> part.render(new PoseStack(), to, 0xF000F0, OverlayTexture.NO_OVERLAY,
                                        layer.getAsJsonObject().has("undyed") ? layer.getAsJsonObject().get("undyed").getAsInt() : -1));
                    }
                    if (!ops.isEmpty()) {
                        parts.add(name, Faces.pack(ops));
                    }
                });
                if (parts.size() > 0) {
                    out.add("parts", parts);
                    return out;
                }
            }
            out.add("layers", layers);
            return out;
        } catch (ReflectiveOperationException | java.io.IOException | RuntimeException | LinkageError e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException t ? t.getCause() : e;
            System.err.println("Copperbrew: how " + stack + " looks worn was not read: " + cause);
            return null;
        }
    }

    /** The parts a slot's armour shows. */
    private static Map<String, ModelPart> parts(HumanoidModel<?> shape, EquipmentSlot slot) {
        Map<String, ModelPart> parts = new LinkedHashMap<>();
        if (slot == EquipmentSlot.HEAD) {
            parts.put("head", shape.head); // with the hat's, a part of it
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
}
