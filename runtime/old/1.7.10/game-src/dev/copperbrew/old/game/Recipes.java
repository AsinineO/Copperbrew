package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.List;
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

    /** A recipe's name: this game has none, only their order. */
    static String id(int number) {
        return Export.namespace() + ":recipe/" + number;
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
            grid.setInventorySlotContents(i, cells.get(i).isJsonNull() ? null : Names.read(Names.parse(cells.get(i).getAsString())));
        }
        JsonObject recipes = new JsonObject();
        List<?> all = CraftingManager.getInstance().getRecipeList();
        for (int n = 0; n < all.size(); n++) {
            IRecipe recipe = (IRecipe) all.get(n);
            try {
                if (recipe.getClass().getName().startsWith("net.minecraft") || !recipe.matches(grid, world)) {
                    continue;
                }
                JsonObject made = new JsonObject();
                made.add("result", stack(recipe.getCraftingResult(grid)));
                JsonArray left = new JsonArray();
                for (int i = 0; i < grid.getSizeInventory(); i++) {
                    ItemStack in = grid.getStackInSlot(i);
                    left.add(stack(in != null && in.getItem().hasContainerItem(in) ? in.getItem().getContainerItem(in) : null));
                }
                made.add("remains", left);
                recipes.add(id(n), made);
            } catch (RuntimeException | LinkageError e) {
                Bridge.once("the recipe " + recipe.getClass().getName(), e);
            }
        }
        done.add("recipes", recipes);
    }

    private static JsonElement stack(ItemStack stack) {
        return Names.empty(stack) ? JsonNull.INSTANCE : Snbt.json(Names.write(stack));
    }
}
