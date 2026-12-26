package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.Locale;
import net.minecraft.item.Item;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;

/** What the mods' items do by their own code. */
final class Items {
    private Items() {
    }

    /** Each action, and the method of {@code Item} that is it, by the name it has in the running game. */
    private static final String[][] ACTIONS = {
        {"use_on", "func_77648_a"}, // onItemUse
        {"use_first", "onItemUseFirst"},
        {"use", "func_77659_a"}, // onItemRightClick
        {"finish", "func_77654_b"}, // onItemUseFinish
        {"release", "func_77615_a"}, // onPlayerStoppedUsing
        {"tick", "onUsingTick"},
        {"entity", "func_111207_a"}, // itemInteractionForEntity
        {"hurt", "func_77644_a"}, // hitEntity
        {"mine", "func_150894_a"}, // onBlockDestroyed
        {"carry", "func_77663_a"}, // onUpdate
    };

    /** One action of the item in the player's hand, as {@code ItemInWorldManager} and {@code EntityPlayer} run it. */
    static void act(JsonObject request, JsonObject done, BridgePlayer player, BridgeWorld world, At pos, int face, float[] hit) {
        int left = request.has("left") ? request.get("left").getAsInt() : 0;
        double[] before = new double[3];
        if (request.get("motion") instanceof JsonArray m) {
            for (int i = 0; i < 3; i++) {
                before[i] = m.get(i).getAsDouble();
            }
        }
        player.motionX = before[0];
        player.motionY = before[1];
        player.motionZ = before[2];
        ItemStack stack = player.getCurrentEquippedItem();
        boolean used = false;
        if (stack != null) {
            String action = request.get("action").getAsString();
            boolean places = stack.getItem() instanceof ItemBlock; // Horizon guesses that
            Client.half(player, (there, mine) -> {
                ItemStack held = mine.getCurrentEquippedItem();
                if (held != null && action.equals("use")) {
                    held.useItemRightClick(there, mine);
                } else if (held != null && !places && action.equals("use_first")) {
                    held.getItem().onItemUseFirst(held, mine, there, pos.x(), pos.y(), pos.z(), face, hit[0], hit[1], hit[2]);
                } else if (held != null && !places && action.equals("use_on")) {
                    held.getItem().onItemUse(held, mine, there, pos.x(), pos.y(), pos.z(), face, hit[0], hit[1], hit[2]);
                }
            });
            switch (action) {
                case "use_first" -> used = stack.getItem().onItemUseFirst(stack, player, world, pos.x(), pos.y(), pos.z(), face, hit[0], hit[1], hit[2]);
                case "use_on" -> {
                    int count = stack.stackSize;
                    int damage = stack.getMetadata();
                    used = stack.tryPlaceItemIntoWorld(player, world, pos.x(), pos.y(), pos.z(), face, hit[0], hit[1], hit[2]);
                    if (player.capabilities.isCreativeMode) {
                        stack.setMetadata(damage);
                        stack.stackSize = count;
                    }
                }
                case "use" -> {
                    player.clearItemInUse();
                    used = player.theItemInWorldManager.tryUseItem(player, world, stack);
                    done.addProperty("using", player.isUsingItem());
                    if (player.isUsingItem()) {
                        done.addProperty("left", player.getItemInUseCount());
                    }
                }
                case "tick" -> {
                    using(player, stack, left);
                    stack.getItem().onUsingTick(stack, player, left);
                    if (left <= 25 && left % 4 == 0) {
                        player.updateItemUse(stack, 5);
                    }
                }
                case "finish" -> {
                    using(player, stack, 0);
                    ItemStack after = stack.onItemUseFinish(world, player);
                    player.inventory.setInventorySlotContents(player.inventory.currentItem, Names.empty(after) ? null : after);
                    player.clearItemInUse();
                }
                case "release" -> {
                    using(player, stack, left);
                    stack.onPlayerStoppedUsing(world, player, left);
                    player.clearItemInUse();
                }
                case "mine" -> stack.onBlockDestroyed(world, world.getBlock(pos.x(), pos.y(), pos.z()), pos.x(), pos.y(), pos.z(), player);
                default -> throw new IllegalArgumentException("unknown item action " + request.get("action"));
            }
        }
        if (stack != null && stack.stackSize <= 0 && player.getCurrentEquippedItem() == stack) {
            player.destroyCurrentEquippedItem();
        }
        done.addProperty("result", used ? "success" : "pass");
        player.reportMotion(before[0], before[1], before[2]);
    }

    private static void using(BridgePlayer player, ItemStack stack, int left) {
        player.itemInUse = stack;
        player.itemInUseCount = left;
    }

    static JsonObject export(ItemStack stack) {
        Item item = stack.getItem();
        java.util.Set<String> actions = new java.util.LinkedHashSet<>();
        if (item instanceof ItemBlock) {
            actions.add("use_on");
        }
        for (String[] action : ACTIONS) {
            if (Export.overrides(item, Item.class, action[1])) {
                actions.add(action[0]);
            }
        }
        if (actions.contains("finish")) { // Horizon counts the ticks of its use
            actions.add("use");
            actions.add("tick");
        }
        if (actions.isEmpty()) {
            return null;
        }
        JsonObject out = new JsonObject();
        JsonArray all = new JsonArray();
        actions.forEach(a -> all.add(new JsonPrimitive(a)));
        out.add("actions", all);
        int duration = item.getMaxItemUseDuration(stack);
        if (duration > 0) {
            out.addProperty("duration", duration);
            out.addProperty("animation", item.getItemUseAction(stack).name().toLowerCase(Locale.ROOT));
        }
        return out;
    }
}
