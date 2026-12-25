package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.Locale;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.CraftingManager;
import net.minecraft.item.crafting.IRecipe;

/** The recipes worked out by their code: Horizon shows a crafting grid, and each says what it makes of it. */
final class Recipes {
    private Recipes() {
    }

    /** A recipe's name as 26.3 can have it. */
    static String id(IRecipe recipe) {
        return recipe.getRegistryName().getNamespace() + ":" + recipe.getRegistryName().getPath().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_./-]", "_");
    }

    static void craft(BridgeWorld world, JsonObject request, JsonObject done) {
        InventoryCrafting grid = new InventoryCrafting(new Container() {
            @Override
            public boolean canInteractWith(EntityPlayer player) {
                return true;
            }
        }, request.get("width").getAsInt(), request.get("height").getAsInt());
        JsonArray cells = request.getAsJsonArray("cells");
        for (int i = 0; i < cells.size(); i++) {
            grid.setInventorySlotContents(i, cells.get(i).isJsonNull() ? ItemStack.EMPTY : Names.read(Names.parse(cells.get(i).getAsString())));
        }
        JsonObject recipes = new JsonObject();
        for (IRecipe recipe : CraftingManager.REGISTRY) {
            try {
                if (Names.vanilla(recipe.getRegistryName()) || !recipe.matches(grid, world)) {
                    continue;
                }
                JsonObject made = new JsonObject();
                made.add("result", stack(recipe.getCraftingResult(grid)));
                JsonArray left = new JsonArray();
                recipe.getRemainingItems(grid).forEach(stack -> left.add(stack(stack)));
                made.add("remains", left);
                recipes.add(id(recipe), made);
            } catch (RuntimeException | LinkageError e) {
                Bridge.once("the recipe " + recipe.getRegistryName(), e);
            }
        }
        done.add("recipes", recipes);
    }

    private static JsonElement stack(ItemStack stack) {
        return stack.isEmpty() ? JsonNull.INSTANCE : Neighbours.json(Names.write(stack));
    }
}
