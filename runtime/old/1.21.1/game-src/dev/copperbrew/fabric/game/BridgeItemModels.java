package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.PoseStack;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;

/** What an item's model draws for a stack, its own renderer's code included, in Minecraft 1.21.1. */
final class BridgeItemModels {
    private BridgeItemModels() {
    }

    /** The faces the stack is drawn with, in the model's own space (a block's: 0 to 1). */
    static OldDraw drawn(ItemStack stack) {
        var renderer = Minecraft.getInstance().getItemRenderer();
        OldDraw out = new OldDraw();
        PoseStack pose = new PoseStack();
        pose.translate(0.5f, 0.5f, 0.5f); // the renderer takes it off again
        renderer.render(stack, ItemDisplayContext.NONE, false, pose, out, 0xF000F0, OverlayTexture.NO_OVERLAY,
                renderer.getModel(stack, null, null, 0));
        return out;
    }

    /** As 26.3's form of it: each sprite drawn, in order, with its tint and how far it is moved. */
    static JsonObject layers(ItemStack stack) {
        JsonObject out = new JsonObject();
        JsonArray parts = new JsonArray();
        out.add("parts", parts);
        Map<String, float[]> seen = new LinkedHashMap<>();
        Map<String, JsonObject> made = new LinkedHashMap<>();
        for (OldDraw.Quad quad : drawn(stack).quads()) {
            String key = quad.sprite() + "|" + quad.color();
            float[] min = seen.computeIfAbsent(key, k -> new float[] {Float.MAX_VALUE, Float.MAX_VALUE});
            made.computeIfAbsent(key, k -> {
                JsonObject part = new JsonObject();
                part.addProperty("sprite", quad.sprite());
                part.addProperty("tint", quad.color());
                return part;
            });
            for (int i = 0; i < 12; i += 3) {
                min[0] = Math.min(min[0], quad.at()[i]);
                min[1] = Math.min(min[1], quad.at()[i + 1]);
            }
        }
        made.forEach((key, part) -> {
            float[] min = seen.get(key);
            JsonArray offset = new JsonArray();
            offset.add(Math.abs(min[0]) > 0.5f ? 0f : min[0]);
            offset.add(Math.abs(min[1]) > 0.5f ? 0f : min[1]);
            offset.add(0f);
            part.add("offset", offset);
            parts.add(part);
        });
        return out;
    }
}
