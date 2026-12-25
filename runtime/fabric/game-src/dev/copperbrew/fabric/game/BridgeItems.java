package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.SpawnEggItem;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * What the mods' items do by their own code: used on a block or in the air, held in use, let go,
 * used on or hitting a creature, breaking a block, carried. Horizon asks for an item only what its
 * class changes from the plain {@link Item} (or {@link BlockItem}), as the export lists it.
 */
final class BridgeItems {
    private BridgeItems() {
    }

    private static final Map<Item, Set<String>> OWN = new IdentityHashMap<>();
    private static final Set<String> REPORTED = new java.util.HashSet<>();

    /** The action a method of {@link Item} (or of its loader's extension) stands for, or null. */
    private static String action(String method) {
        return switch (method) {
            case "useOn", "place", "getPlacementState", "updatePlacementContext", "canPlace", "placeBlock" -> "use_on";
            case "onItemUseFirst" -> "use_first";
            case "use" -> "use";
            case "finishUsingItem" -> "finish";
            case "releaseUsing" -> "release";
            case "onUseTick" -> "tick";
            case "interactLivingEntity" -> "entity";
            case "hurtEnemy" -> "hurt";
            case "mineBlock" -> "mine";
            case "inventoryTick" -> "carry";
            default -> null;
        };
    }

    /** The actions the item's class (or a class between it and the plain item) has code of its own for. */
    static Set<String> own(Item item) {
        return OWN.computeIfAbsent(item, i -> {
            Set<String> own = new TreeSet<>();
            for (Class<?> c = i.getClass(); c != Item.class && c != BlockItem.class && c != SpawnEggItem.class; c = c.getSuperclass()) {
                try {
                    for (var method : c.getDeclaredMethods()) {
                        String action = action(method.getName());
                        if (action != null) {
                            own.add(action);
                        }
                    }
                } catch (LinkageError e) {
                    // A class naming what is not installed: what its methods are cannot be asked, so all are run.
                    own.addAll(Set.of("use_on", "use", "entity"));
                }
            }
            if (own.contains("finish")) {
                own.add("use"); // Eaten or drunk by its own code from the first bite: see components.
                own.add("tick");
            }
            return own;
        });
    }

    /**
     * An item with its own end of use keeps its {@code consumable} from Horizon, which would eat it
     * a second time: its own code eats it.
     */
    static void components(Item item, JsonObject components) {
        if (own(item).contains("finish") && components.remove("minecraft:consumable") == null && eaten(item)) {
            components.add("!minecraft:consumable", new JsonObject());
        }
    }

    private static boolean eaten(Item item) {
        return item.components().has(net.minecraft.core.component.DataComponents.CONSUMABLE);
    }

    /** What Horizon is to ask of the item; null for one that is as any other. */
    static JsonObject export(Item item, boolean placesItself) {
        Set<String> actions = new TreeSet<>(own(item));
        if (placesItself) {
            actions.add("use_on");
        }
        if (actions.isEmpty()) {
            return null;
        }
        JsonObject out = new JsonObject();
        JsonArray list = new JsonArray();
        actions.forEach(list::add);
        out.add("actions", list);
        if (actions.contains("use")) {
            try {
                ItemStack stack = new ItemStack(item);
                int duration = item.getUseDuration(stack, null);
                if (duration > 0) {
                    out.addProperty("duration", duration);
                    out.addProperty("animation", item.getUseAnimation(stack).name().toLowerCase(java.util.Locale.ROOT));
                }
            } catch (RuntimeException | LinkageError e) {
                // It needs a user or a world to say: said when it is used.
            }
        }
        return out;
    }

    /** One action of the item in the player's hand, as {@code ServerPlayerGameMode} and {@code LivingEntity} run it. */
    static void act(JsonObject request, JsonObject done, BridgePlayer player, BridgeLevel level, InteractionHand hand, BlockHitResult hit) {
        String action = request.get("action").getAsString();
        int left = request.has("left") ? request.get("left").getAsInt() : 0;
        Vec3 before = Vec3.ZERO;
        if (request.get("motion") instanceof JsonArray m) {
            before = new Vec3(m.get(0).getAsDouble(), m.get(1).getAsDouble(), m.get(2).getAsDouble());
        }
        player.setDeltaMovement(before);
        ItemStack stack = player.getItemInHand(hand);
        InteractionResult result = InteractionResult.PASS;
        switch (action) {
            case "use_first" -> result = useFirst(stack, new UseOnContext(player, hand, hit));
            case "use_on" -> {
                int count = stack.getCount();
                result = stack.useOn(new UseOnContext(player, hand, hit));
                if (player.isCreative()) {
                    stack.setCount(count);
                }
            }
            case "use" -> {
                player.stopUsingItem(); // a use Horizon ended without a word (another slot selected)
                result = use(stack, level, player, hand);
                done.addProperty("using", player.isUsingItem());
                if (player.isUsingItem()) {
                    done.addProperty("left", player.getUseItemRemainingTicks());
                }
            }
            case "tick" -> {
                player.using(left);
                stack.onUseTick(level, player, left);
                bite(stack, player, left);
            }
            case "finish" -> {
                player.using(0);
                player.setItemInHand(hand, stack.finishUsingItem(level, player));
                player.stopUsingItem();
            }
            case "release" -> {
                player.using(left);
                stack.releaseUsing(level, player, left);
                player.stopUsingItem();
            }
            case "mine" -> {
                int worn = stack.getDamageValue();
                boolean horizonWears = stack.has(net.minecraft.core.component.DataComponents.TOOL);
                stack.mineBlock(level, level.getBlockState(hit.getBlockPos()), hit.getBlockPos(), player);
                if (horizonWears && !stack.isEmpty()) {
                    stack.setDamageValue(worn);
                }
            }
            default -> throw new IllegalArgumentException("unknown item action " + action);
        }
        done.addProperty("result", Bridge.resultName(result));
        player.reportMotion(before);
    }

    /** The item's own part of its hit on a creature, after the hit. */
    static void hurt(ItemStack held, net.minecraft.world.entity.LivingEntity living, BridgePlayer player) {
        held.hurtEnemy(living, player);
    }

    /** {@code ItemStack.use}, and the item it turned into put in the hand. */
    private static InteractionResult use(ItemStack stack, BridgeLevel level, Player player, InteractionHand hand) {
        InteractionResult result = stack.use(level, player, hand);
        if (result instanceof InteractionResult.Success success && success.heldItemTransformedTo() != null) {
            player.setItemInHand(hand, success.heldItemTransformedTo());
        }
        return result;
    }

    /** The crumbs and sounds of eating, which Horizon leaves to the item's own code. */
    private static void bite(ItemStack stack, BridgePlayer player, int left) {
        var consumable = stack.get(net.minecraft.core.component.DataComponents.CONSUMABLE);
        if (consumable != null && consumable.shouldEmitParticlesAndSounds(left)) {
            consumable.emitParticlesAndSounds(player.getRandom(), player, stack, 5);
        }
    }

    /** NeoForge's and Forge's {@code onItemUseFirst}, before the block's own turn. */
    private static InteractionResult useFirst(ItemStack stack, UseOnContext context) {
        try {
            return (InteractionResult) ItemStack.class.getMethod("onItemUseFirst", UseOnContext.class).invoke(stack, context);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw new IllegalStateException(e.getCause());
        } catch (ReflectiveOperationException e) {
            return InteractionResult.PASS; // Fabric has none: a mod's own method of that name.
        }
    }

    /** The mods' items a player carries tick, as {@code Inventory.tick} calls them; vanilla's are Horizon's. */
    static void carried(BridgePlayer player, ServerLevel level) {
        var inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack.isEmpty() || !own(stack.getItem()).contains("carry") || stack.getItem().getClass().getName().startsWith("net.minecraft.")) {
                continue;
            }
            try {
                tick(stack, player, level, slot);
            } catch (RuntimeException | LinkageError e) {
                if (REPORTED.add(stack.getItem().getClass().getName() + e.getClass())) {
                    System.err.println("Copperbrew: " + stack.getItem() + " failed while carried (logged once): " + e
                            + (e.getStackTrace().length > 0 ? " at " + e.getStackTrace()[0] : ""));
                }
            }
        }
    }

    private static void tick(ItemStack stack, BridgePlayer player, ServerLevel level, int slot) {
        stack.inventoryTick(level, player, switch (slot) {
            case 36 -> EquipmentSlot.FEET;
            case 37 -> EquipmentSlot.LEGS;
            case 38 -> EquipmentSlot.CHEST;
            case 39 -> EquipmentSlot.HEAD;
            case 40 -> EquipmentSlot.OFFHAND;
            default -> slot == player.getInventory().getSelectedSlot() ? EquipmentSlot.MAINHAND : null;
        });
    }
}
