package dev.copperbrew.fabric.game;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

/**
 * The loaders' events for a player's click on any block or entity, vanilla's too, before the game
 * acts on it: Fabric API's {@code UseBlockCallback} and its kin, NeoForge's through its
 * {@code CommonHooks}. Each is found by name, so the shared game side builds without either.
 * {@code PASS} lets the click go on; anything else is the click's answer and ends it.
 */
final class BridgeClicks {
    private BridgeClicks() {
    }

    private static final String FABRIC = "net.fabricmc.fabric.api.event.player.";
    private static final java.util.Set<String> REPORTED = new java.util.HashSet<>();

    static InteractionResult useBlock(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        Object event = neo("onRightClickBlock", player, hand, hit.getBlockPos(), hit);
        if (canceled(event) && read(event, "getCancellationResult") instanceof InteractionResult result) {
            return result;
        }
        if (fabric("UseBlockCallback", "EVENT", player, level, hand, hit) instanceof InteractionResult r && r != InteractionResult.PASS) {
            return r;
        }
        return ownSmithing(player, level, hand, hit);
    }

    /**
     * A smithing table, when a mod has smithing recipes of its own kind: Horizon skips those and tells
     * nobody what lies in its table's slots, so the table's Java menu opens, which knows them all.
     * shortcut: with such recipes in mods of both loaders the first loader's menu opens, until Horizon hands over the slots.
     */
    private static InteractionResult ownSmithing(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        BlockState state = level.getBlockState(hit.getBlockPos());
        if (hand != InteractionHand.MAIN_HAND || !state.is(net.minecraft.world.level.block.Blocks.SMITHING_TABLE)
                || player.isSecondaryUseActive() && !(player.getMainHandItem().isEmpty() && player.getOffhandItem().isEmpty())
                || level.getServer().getRecipeManager().getRecipes().stream().noneMatch(r -> r.value() instanceof net.minecraft.world.item.crafting.SmithingRecipe own
                        && !"minecraft".equals(net.minecraft.core.registries.BuiltInRegistries.RECIPE_SERIALIZER.getKey(own.getSerializer()).getNamespace()))) {
            return InteractionResult.PASS;
        }
        return state.useWithoutItem(level, player, hit);
    }

    static InteractionResult useItem(Player player, Level level, InteractionHand hand) {
        if (neo("onItemRightClick", player, hand) instanceof InteractionResult result) {
            return result;
        }
        return fabric("UseItemCallback", "EVENT", player, level, hand) instanceof InteractionResult r ? r : InteractionResult.PASS;
    }

    static InteractionResult attackBlock(Player player, Level level, BlockPos pos, Direction face) {
        if (canceled(neo("onLeftClickBlock", player, pos, face, ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK))) {
            return InteractionResult.FAIL;
        }
        return fabric("AttackBlockCallback", "EVENT", player, level, InteractionHand.MAIN_HAND, pos, face)
                instanceof InteractionResult r ? r : InteractionResult.PASS;
    }

    static InteractionResult useEntity(Player player, Level level, InteractionHand hand, Entity entity) {
        if (neo("onInteractEntity", player, entity, hand, entity.position()) instanceof InteractionResult result) {
            return result;
        }
        return fabric("UseEntityCallback", "EVENT", player, level, hand, entity, null) instanceof InteractionResult r ? r : InteractionResult.PASS;
    }

    static InteractionResult attackEntity(Player player, Level level, Entity entity) {
        if (Boolean.FALSE.equals(neo("onPlayerAttackTarget", player, entity))) {
            return InteractionResult.FAIL;
        }
        return fabric("AttackEntityCallback", "EVENT", player, level, InteractionHand.MAIN_HAND, entity, null)
                instanceof InteractionResult r ? r : InteractionResult.PASS;
    }

    static InteractionResult breakBlock(Player player, Level level, BlockPos pos, BlockState state) {
        if (canceled(neo("fireBlockBreak", level, player.isCreative() ? GameType.CREATIVE : GameType.SURVIVAL, player, pos, state))) {
            return InteractionResult.FAIL;
        }
        return Boolean.FALSE.equals(fabric("PlayerBlockBreakEvents", "BEFORE", level, player, pos, state, level.getBlockEntity(pos)))
                ? InteractionResult.FAIL : InteractionResult.PASS;
    }

    private static boolean canceled(Object event) {
        return event != null && Boolean.TRUE.equals(read(event, "isCanceled"));
    }

    private static Object read(Object event, String getter) {
        try {
            return event.getClass().getMethod(getter).invoke(event);
        } catch (ReflectiveOperationException | RuntimeException e) {
            report(getter, e);
            return null;
        }
    }

    /** One of NeoForge's hooks, by its name and arguments; null on another loader. */
    private static Object neo(String name, Object... args) {
        Class<?> hooks;
        try {
            hooks = Class.forName("net.neoforged.neoforge.common.CommonHooks");
        } catch (ClassNotFoundException | LinkageError notNeoForge) {
            return null;
        }
        for (Method m : hooks.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == args.length && takes(m, args)) {
                return invoke(name, m, null, args);
            }
        }
        report(name, new NoSuchMethodException(name));
        return null;
    }

    private static boolean takes(Method method, Object[] args) {
        for (int i = 0; i < args.length; i++) {
            Class<?> type = method.getParameterTypes()[i];
            if (args[i] != null && !type.isPrimitive() && !type.isInstance(args[i])) {
                return false;
            }
        }
        return true;
    }

    /** One of Fabric API's events, called with every mod's listener; null without Fabric API. */
    private static Object fabric(String holder, String field, Object... args) {
        try {
            var event = Class.forName(FABRIC + holder).getField(field);
            Object invoker = Class.forName("net.fabricmc.fabric.api.event.Event").getMethod("invoker").invoke(event.get(null));
            var callback = (Class<?>) ((java.lang.reflect.ParameterizedType) event.getGenericType()).getActualTypeArguments()[0];
            for (Method m : callback.getMethods()) {
                if (Modifier.isAbstract(m.getModifiers())) {
                    return invoke(holder, m, invoker, args);
                }
            }
        } catch (ClassNotFoundException notFabricApi) {
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            report(holder, e);
        }
        return null;
    }

    private static Object invoke(String name, Method method, Object on, Object... args) {
        try {
            return method.invoke(on, args);
        } catch (InvocationTargetException e) {
            report(name, e.getCause());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            report(name, e);
        }
        return null;
    }

    /** A mod's handler that fails is logged once for each kind of failure; the click goes on. */
    private static void report(String event, Throwable e) {
        StackTraceElement where = e.getStackTrace().length > 0 ? e.getStackTrace()[0] : null;
        if (REPORTED.add(event + e.getClass().getName() + where)) {
            System.err.println("Copperbrew: a mod's " + event + " handler failed (logged once): " + e
                    + (where == null ? "" : " at " + where));
        }
    }
}
