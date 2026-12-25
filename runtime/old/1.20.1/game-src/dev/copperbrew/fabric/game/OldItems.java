package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.DiggerItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TieredItem;
import net.minecraft.world.item.UseAnim;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;

/** Items and recipes from before items had components: what an item's own code says, as 26.3's components. */
final class OldItems {
    private OldItems() {
    }

    /** The item's components that differ from its template's, as 26.3 writes them. */
    static JsonObject components(Item item, Item template) {
        JsonObject own = components(item);
        JsonObject base = components(template);
        JsonObject out = new JsonObject();
        own.entrySet().forEach(e -> {
            if (!e.getValue().equals(base.get(e.getKey()))) {
                out.add(e.getKey(), e.getValue());
            }
        });
        base.keySet().stream().filter(key -> !own.has(key)).forEach(key -> out.add("!" + key, new JsonObject()));
        return out;
    }

    private static JsonObject components(Item item) {
        JsonObject out = new JsonObject();
        ItemStack stack = new ItemStack(item);
        out.addProperty("minecraft:max_stack_size", stack.getMaxStackSize());
        if (stack.getMaxDamage() > 0) {
            out.addProperty("minecraft:max_damage", stack.getMaxDamage());
            out.addProperty("minecraft:damage", 0);
        }
        String rarity = stack.getRarity().name().toLowerCase(java.util.Locale.ROOT);
        out.addProperty("minecraft:rarity", List.of("common", "uncommon", "rare", "epic").contains(rarity) ? rarity : "epic");
        if (item.isFireResistant()) {
            JsonObject resists = new JsonObject();
            resists.addProperty("types", "#minecraft:is_fire");
            out.add("minecraft:damage_resistant", resists);
        }
        if (item.getEnchantmentValue() > 0) {
            JsonObject enchantable = new JsonObject();
            enchantable.addProperty("value", item.getEnchantmentValue());
            out.add("minecraft:enchantable", enchantable);
        }
        var food = item.getFoodProperties();
        if (food != null) {
            JsonObject o = new JsonObject();
            o.addProperty("nutrition", food.getNutrition());
            o.addProperty("saturation", food.getNutrition() * food.getSaturationModifier() * 2);
            if (food.canAlwaysEat()) {
                o.addProperty("can_always_eat", true);
            }
            out.add("minecraft:food", o);
            JsonObject consumable = new JsonObject();
            consumable.addProperty("consume_seconds", stack.getUseDuration() / 20f);
            if (stack.getUseAnimation() == UseAnim.DRINK) {
                consumable.addProperty("animation", "drink");
            }
            JsonArray effects = new JsonArray();
            for (var pair : food.getEffects()) {
                JsonObject effect = new JsonObject();
                effect.addProperty("id", BuiltInRegistries.MOB_EFFECT.getKey(pair.getFirst().getEffect()).toString());
                effect.addProperty("duration", pair.getFirst().getDuration());
                effect.addProperty("amplifier", pair.getFirst().getAmplifier());
                JsonArray one = new JsonArray();
                one.add(effect);
                JsonObject applies = new JsonObject();
                applies.addProperty("type", "minecraft:apply_effects");
                applies.add("effects", one);
                applies.addProperty("probability", pair.getSecond());
                effects.add(applies);
            }
            if (!effects.isEmpty()) {
                consumable.add("on_consume_effects", effects);
            }
            out.add("minecraft:consumable", consumable);
        }
        JsonArray modifiers = new JsonArray();
        for (EquipmentSlot slot : EquipmentSlot.values()) {
            stack.getAttributeModifiers(slot).forEach((attribute, modifier) -> {
                String type = attribute(attribute);
                if (type.startsWith("minecraft:")) {
                    modifiers.add(modifier(type, modifier, slot));
                }
            });
        }
        if (!modifiers.isEmpty()) {
            out.add("minecraft:attribute_modifiers", modifiers);
        }
        Ingredient mends = item instanceof TieredItem tool ? tool.getTier().getRepairIngredient()
                : item instanceof ArmorItem armor ? armor.getMaterial().getRepairIngredient() : null;
        if (mends != null && mends.getItems().length > 0) {
            TreeSet<String> ids = new TreeSet<>();
            for (ItemStack one : mends.getItems()) {
                ids.add(Later.item(BuiltInRegistries.ITEM.getKey(one.getItem()).toString()));
            }
            JsonArray items = new JsonArray();
            ids.forEach(items::add);
            JsonObject repairable = new JsonObject();
            repairable.add("items", items);
            out.add("minecraft:repairable", repairable);
        }
        if (item instanceof DiggerItem tool) {
            out.add("minecraft:tool", tool(tool));
        }
        return out;
    }

    private static final String[] LEVELS = {"wooden", "stone", "iron", "diamond", "netherite"};

    private static JsonObject tool(DiggerItem tool) {
        JsonObject no = new JsonObject();
        no.addProperty("blocks", "#minecraft:incorrect_for_" + LEVELS[Math.max(0, Math.min(tool.getTier().getLevel(), 4))] + "_tool");
        no.addProperty("correct_for_drops", false);
        JsonObject yes = new JsonObject();
        try {
            var blocks = Names.declaredField(DiggerItem.class, "blocks");
            blocks.setAccessible(true);
            yes.addProperty("blocks", "#" + ((net.minecraft.tags.TagKey<?>) blocks.get(tool)).location());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        yes.addProperty("speed", tool.getTier().getSpeed());
        yes.addProperty("correct_for_drops", true);
        JsonArray rules = new JsonArray();
        rules.add(no);
        rules.add(yes);
        JsonObject out = new JsonObject();
        out.add("rules", rules);
        return out;
    }

    private static JsonObject modifier(String type, AttributeModifier modifier, EquipmentSlot slot) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        // The two a held weapon shows its own way have names of their own now.
        o.addProperty("id", slot == EquipmentSlot.MAINHAND && type.endsWith(":attack_damage") ? "minecraft:base_attack_damage"
                : slot == EquipmentSlot.MAINHAND && type.endsWith(":attack_speed") ? "minecraft:base_attack_speed"
                : slot.getType() == EquipmentSlot.Type.ARMOR ? "minecraft:armor." + slot.getName() : "minecraft:" + modifier.getId());
        o.addProperty("amount", modifier.getAmount());
        o.addProperty("operation", switch (modifier.getOperation()) {
            case ADDITION -> "add_value";
            case MULTIPLY_BASE -> "add_multiplied_base";
            case MULTIPLY_TOTAL -> "add_multiplied_total";
        });
        o.addProperty("slot", slot.getName());
        return o;
    }

    /** An attribute's name without the kind of creature it was for ({@code generic.}, {@code player.}). */
    static String attribute(Attribute attribute) {
        ResourceLocation id = BuiltInRegistries.ATTRIBUTE.getKey(attribute);
        return id == null ? "" : id.getNamespace().equals("minecraft") ? "minecraft:" + id.getPath().replaceFirst("^(generic|player|zombie|horse)\\.", "")
                : id.toString();
    }

    /** Where a data pack keeps a registry's files. */
    static String folder(ResourceLocation registry) {
        return registry.getNamespace().equals("minecraft") ? registry.getPath() : registry.getNamespace() + "/" + registry.getPath();
    }

    static Optional<Ingredient> ingredient(JsonObject json) {
        try {
            return Optional.of(Ingredient.fromJson(json));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** {@link BridgeRecipeData#craft}: recipes are handed the whole grid here, not its filled part. */
    static void craft(BridgeServer server, net.minecraft.world.level.Level level, JsonObject request, JsonObject done) {
        int width = request.get("width").getAsInt();
        int height = request.get("height").getAsInt();
        var grid = new net.minecraft.world.inventory.TransientCraftingContainer(new net.minecraft.world.inventory.AbstractContainerMenu(null, -1) {
            @Override
            public ItemStack quickMoveStack(net.minecraft.world.entity.player.Player player, int slot) {
                return ItemStack.EMPTY;
            }

            @Override
            public boolean stillValid(net.minecraft.world.entity.player.Player player) {
                return true;
            }

            @Override
            public void slotsChanged(net.minecraft.world.Container changed) {
            }
        }, width, height);
        List<JsonElement> cells = new ArrayList<>(request.getAsJsonArray("cells").asList());
        for (int i = 0; i < cells.size(); i++) {
            grid.setItem(i, BridgePlayer.decode(cells.get(i).isJsonNull() ? null : cells.get(i).getAsString()));
        }
        JsonObject recipes = new JsonObject();
        for (var any : server.getRecipeManager().getRecipes()) {
            if (!(any instanceof CraftingRecipe recipe)
                    || "minecraft".equals(BuiltInRegistries.RECIPE_SERIALIZER.getKey(recipe.getSerializer()).getNamespace())) {
                continue;
            }
            try {
                if (!recipe.matches(grid, level)) {
                    continue;
                }
                JsonObject made = new JsonObject();
                made.add("result", BridgeRecipeData.stack(recipe.assemble(grid, server.registryAccess())));
                JsonArray left = new JsonArray();
                for (ItemStack remains : recipe.getRemainingItems(grid)) {
                    left.add(remains.isEmpty() ? JsonNull.INSTANCE : BridgeRecipeData.stack(remains));
                }
                made.add("remains", left);
                recipes.add(recipe.getId().toString(), made);
            } catch (RuntimeException | LinkageError e) {
                System.err.println("Copperbrew: recipe " + recipe.getId() + " failed: " + e);
            }
        }
        done.add("recipes", recipes);
    }
}
