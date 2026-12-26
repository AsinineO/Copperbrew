package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Locale;
import net.minecraft.item.Item;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumActionResult;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** What the mods' items do by their own code. */
final class Items {
    private Items() {
    }

    /** Each action, and the method of {@code Item} that is it, by the name it has in the running game. */
    private static final String[][] ACTIONS = {
        {"use_on", "func_180614_a"}, // onItemUse
        {"use_first", "onItemUseFirst"},
        {"use", "func_77659_a"}, // onItemRightClick
        {"finish", "func_77654_b"}, // onItemUseFinish
        {"release", "func_77615_a"}, // onPlayerStoppedUsing
        {"tick", "onUsingTick"},
        {"entity", "func_111207_a"}, // itemInteractionForEntity
        {"hurt", "func_77644_a"}, // hitEntity
        {"mine", "func_179218_a"}, // onBlockDestroyed
        {"carry", "func_77663_a"}, // onUpdate
    };

    /** One action of the item in the player's hand, as {@code PlayerInteractionManager} and {@code EntityLivingBase} run it. */
    static void act(JsonObject request, JsonObject done, BridgePlayer player, BridgeWorld world, EnumHand hand, BlockPos pos, EnumFacing face, Vec3d hit) {
        int left = request.has("left") ? request.get("left").getAsInt() : 0;
        Vec3d before = request.get("motion") instanceof JsonArray m ? Ops.vector(m) : Vec3d.ZERO;
        player.motionX = before.x;
        player.motionY = before.y;
        player.motionZ = before.z;
        ItemStack stack = player.getHeldItem(hand);
        EnumActionResult result = EnumActionResult.PASS;
        float x = (float) (hit.x - pos.getX());
        float y = (float) (hit.y - pos.getY());
        float z = (float) (hit.z - pos.getZ());
        String action = request.get("action").getAsString();
        boolean places = stack.getItem() instanceof ItemBlock; // Horizon guesses that
        if (!stack.isEmpty() && (action.equals("use") || !places && action.startsWith("use_"))) {
            Client.half(player, hand, (there, mine) -> {
                ItemStack held = mine.getHeldItem(hand);
                if (action.equals("use")) {
                    held.useItemRightClick(there, mine, hand);
                } else if (action.equals("use_first")) {
                    held.getItem().onItemUseFirst(mine, there, pos, face, x, y, z, hand);
                } else {
                    held.onItemUse(mine, there, pos, hand, face, x, y, z);
                }
            });
        }
        switch (action) {
            case "use_first" -> result = stack.getItem().onItemUseFirst(player, world, pos, face, x, y, z, hand);
            case "use_on" -> {
                int count = stack.getCount();
                int damage = stack.getItemDamage();
                result = stack.onItemUse(player, world, pos, hand, face, x, y, z);
                if (player.capabilities.isCreativeMode) {
                    stack.setItemDamage(damage);
                    stack.setCount(count);
                }
            }
            case "use" -> {
                player.resetActiveHand();
                var answer = stack.useItemRightClick(world, player, hand);
                result = answer.getType();
                if (answer.getResult() != stack) {
                    player.setHeldItem(hand, answer.getResult());
                }
                done.addProperty("using", player.isHandActive());
                if (player.isHandActive()) {
                    done.addProperty("left", player.getItemInUseCount());
                }
            }
            case "tick" -> {
                using(player, hand, left);
                stack.getItem().onUsingTick(stack, player, left);
                if (left <= 25 && left % 4 == 0) {
                    player.updateItemUse(stack, 5);
                }
            }
            case "finish" -> {
                using(player, hand, 0);
                player.setHeldItem(hand, stack.onItemUseFinish(world, player));
                player.resetActiveHand();
            }
            case "release" -> {
                using(player, hand, left);
                stack.onPlayerStoppedUsing(world, player, left);
                player.resetActiveHand();
            }
            case "mine" -> stack.onBlockDestroyed(world, world.getBlockState(pos), pos, player);
            default -> throw new IllegalArgumentException("unknown item action " + request.get("action"));
        }
        done.addProperty("result", Ops.name(result));
        player.reportMotion(before.x, before.y, before.z);
    }

    private static void using(BridgePlayer player, EnumHand hand, int left) {
        if (!player.isHandActive()) {
            player.setActiveHand(hand);
        }
        player.activeItemStack = player.getHeldItem(hand);
        player.activeItemStackUseCount = left;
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
        actions.forEach(all::add);
        out.add("actions", all);
        int duration = item.getMaxItemUseDuration(stack);
        if (duration > 0) {
            out.addProperty("duration", duration);
            out.addProperty("animation", item.getItemUseAction(stack).name().toLowerCase(Locale.ROOT));
        }
        return out;
    }
}
