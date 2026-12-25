package dev.copperbrew.fabric;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * The point in Minecraft's start-up where Fabric runs mod entrypoints, reproduced without patching
 * Minecraft. Fabric API's registry-sync module patches {@code Bootstrap.bootStrap()} so that it does
 * not call {@code BuiltInRegistries.bootStrap()}, which freezes the built-in registries, and calls it
 * after the entrypoints have run instead ({@code BootstrapMixin}, {@code MainMixin}). Mods register
 * their blocks and items in {@code onInitialize}, so the registries must still be open then.
 *
 * <p>Copperbrew replaces loaders' patch layers with host hooks (the plan's rule), so the front end
 * runs Minecraft 26.3's bootstrap steps itself, in its order, minus the freeze; then the
 * entrypoints; then the freeze and vanilla's own checks. The steps are those of 26.3's
 * {@code Bootstrap.bootStrap()}; another Minecraft version needs its own list. Vanilla is reached by
 * reflection, so the front end builds without the game on the classpath.
 */
final class GameStart {
    private GameStart() {}

    /**
     * Before the client entrypoints: the client's stand-ins ({@code Minecraft.getInstance()}, its
     * options not made yet), as Minecraft runs them from its own constructor. Fabric API's key
     * mapping registry, for one, checks the options are not there yet. Only where the bridge's game
     * side is on the classpath.
     */
    static void beforeClientEntrypoints() {
        try {
            load("dev.copperbrew.fabric.game.BridgeClient").getMethod("installEarly").invoke(null);
        } catch (ClassNotFoundException e) {
            // No bridge game side: nothing stands in for the client.
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the client's stand-ins could not be made before the client entrypoints: " + e);
        }
    }

    /**
     * Bootstraps Minecraft with its registries left open. With Mixin running, Fabric API's own
     * patch ({@code BootstrapMixin}) keeps them open, so this is Minecraft's own
     * {@code Bootstrap.bootStrap()}; without it, the front end runs the same steps itself.
     */
    static void beforeEntrypoints(boolean mixin) throws ReflectiveOperationException {
        call("net.minecraft.SharedConstants", "tryDetectVersion");
        if (mixin) {
            call("net.minecraft.server.Bootstrap", "bootStrap");
            return;
        }
        Class<?> bootstrap = load("net.minecraft.server.Bootstrap");
        Field done = bootstrap.getDeclaredField("isBootstrapped");
        done.setAccessible(true);
        if (done.getBoolean(null)) {
            return;
        }
        done.setBoolean(null, true);
        // Creating BuiltInRegistries registers vanilla's own entries.
        load("net.minecraft.core.registries.BuiltInRegistries");
        call("net.minecraft.world.level.block.FireBlock", "bootStrap");
        call("net.minecraft.commands.arguments.selector.options.EntitySelectorOptions", "bootStrap");
        call("net.minecraft.core.dispenser.DispenseItemBehavior", "bootStrap");
        call("net.minecraft.core.cauldron.CauldronInteractions", "bootStrap");
        // In place of BuiltInRegistries.bootStrap(), as Fabric does: fill and bind the registries
        // without freezing them.
        call("net.minecraft.core.registries.BuiltInRegistries", "createContents");
    }

    /**
     * The rest of {@code BuiltInRegistries.bootStrap()} (freeze, then validate the root registry;
     * its {@code createContents()} already ran), then the checks vanilla runs at the end of its
     * bootstrap.
     */
    static void afterEntrypoints(boolean mixin) throws ReflectiveOperationException {
        try {
            call("dev.copperbrew.compat.OldType", "settle");
        } catch (ClassNotFoundException e) {
            // No game side: no translated mods either.
        }
        if (mixin) {
            // Fabric API's BuiltInRegistriesMixin makes the second createContents() do nothing,
            // so this freezes and validates, as Fabric API's MainMixin does after the entrypoints.
            call("net.minecraft.core.registries.BuiltInRegistries", "bootStrap");
            call("net.minecraft.world.item.CreativeModeTabs", "validate");
            call("net.minecraft.world.level.storage.loot.parameters.LootContextParamSets", "validate");
            return;
        }
        Class<?> registries = load("net.minecraft.core.registries.BuiltInRegistries");
        call("net.minecraft.core.registries.BuiltInRegistries", "freeze");
        Field root = registries.getDeclaredField("REGISTRY");
        Class<?> registryType = load("net.minecraft.core.Registry");
        Method validate = registries.getDeclaredMethod("validate", registryType);
        validate.setAccessible(true);
        validate.invoke(null, root.get(null));
        call("net.minecraft.world.item.CreativeModeTabs", "validate");
        call("net.minecraft.world.level.storage.loot.parameters.LootContextParamSets", "validate");
    }

    private static Class<?> load(String name) throws ClassNotFoundException {
        return Class.forName(name, true, Thread.currentThread().getContextClassLoader());
    }

    private static void call(String className, String method) throws ReflectiveOperationException {
        Method m = load(className).getDeclaredMethod(method);
        m.setAccessible(true);
        m.invoke(null);
    }
}
