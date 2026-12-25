package dev.copperbrew.old;

import cpw.mods.modlauncher.Launcher;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.extensibility.IMixinErrorHandler;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.transformer.Config;

/**
 * One mod's patch (mixin) that finds nothing to change, or that clashes with another mod's or the loader's, is
 * left out with a line in the log: Java's Minecraft would stop there, and all this engine's mods with it. The
 * class it failed on is made again from the start, for the patch may have changed half of it by then.
 */
public final class Patches implements IMixinErrorHandler {
    private static final Pattern NAMED = Pattern.compile("(\\S+?\\.json):(\\S+?) from mod ");
    private static volatile String failed;

    /** Before the game's classes load. */
    static void mayMiss() {
        try {
            Mixins.registerErrorHandlerClass(Patches.class.getName());
            for (Config each : Mixins.getConfigs()) {
                needNotFind(each.getConfig());
            }
            for (Object config : configs()) {
                needNotFind(config);
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> plugins = (Map<String, Object>) read(read(Launcher.INSTANCE, "launchPlugins"), "plugins");
            Object mixin = plugins.get("mixin");
            Class<?> kind = Class.forName("cpw.mods.modlauncher.serviceapi.ILaunchPluginService");
            plugins.put("mixin", Proxy.newProxyInstance(kind.getClassLoader(), new Class<?>[] {kind}, (self, method, args) -> {
                ClassNode node = null;
                if (args != null && method.getName().startsWith("processClass")) {
                    for (Object arg : args) {
                        node = arg instanceof ClassNode ? (ClassNode) arg : node;
                    }
                }
                ClassNode before = node == null || patchesOf(node.name) == 0 ? null : new ClassNode();
                if (before != null) {
                    node.accept(before);
                }
                while (true) {
                    try {
                        return method.invoke(mixin, args);
                    } catch (InvocationTargetException e) {
                        if (before == null || !leftOut(node.name, e.getCause())) {
                            throw e.getCause();
                        }
                        ClassNode again = new ClassNode();
                        before.accept(again);
                        for (Field field : ClassNode.class.getFields()) {
                            if (!Modifier.isStatic(field.getModifiers())) {
                                field.set(node, field.get(again));
                            }
                        }
                    }
                }
            }));
        } catch (ReflectiveOperationException e) {
            System.err.println("Copperbrew: a mod's patch that fails stops the others: " + e);
        }
    }

    /** A patch no longer must find its place, unless it says so itself. */
    private static void needNotFind(Object config) throws ReflectiveOperationException {
        Object options = read(config, "injectorOptions");
        Field needed = options.getClass().getDeclaredField("defaultRequireValue");
        needed.setAccessible(true);
        needed.setInt(options, 0);
    }

    private static Collection<?> configs() throws ReflectiveOperationException {
        Object transformer = MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
        return transformer == null ? List.of() : (Collection<?>) read(read(transformer, "processor"), "configs");
    }

    private static int patchesOf(String name) throws ReflectiveOperationException {
        int count = 0;
        for (Object config : configs()) {
            List<?> those = (List<?>) ((Map<?, ?>) read(config, "mixinMapping")).get(name.replace('/', '.'));
            count += those == null ? 0 : those.size();
        }
        return count;
    }

    /** Takes the patch the error is about off the class; false where that is not known. */
    private static boolean leftOut(String name, Throwable error) throws ReflectiveOperationException {
        String which = failed;
        failed = null;
        for (Throwable each = error; which == null && each != null; each = each.getCause()) {
            Matcher named = NAMED.matcher(String.valueOf(each.getMessage()));
            which = named.find() ? named.group(1) + ":" + named.group(2) : null;
        }
        boolean found = false;
        for (Object config : which == null ? List.of() : configs()) {
            List<?> those = (List<?>) ((Map<?, ?>) read(config, "mixinMapping")).get(name.replace('/', '.'));
            String wanted = which;
            found |= those != null && those.removeIf(patch -> wanted.equals(said((IMixinInfo) patch)));
        }
        if (found) {
            Throwable cause = error;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            System.err.println("skipped patch " + which + " of " + name + ": " + cause.getMessage());
        }
        return found;
    }

    private static String said(IMixinInfo patch) {
        return patch.getConfig().getName() + ":" + patch.getName();
    }

    private static Object read(Object from, String name) throws ReflectiveOperationException {
        for (Class<?> kind = from.getClass(); kind != null; kind = kind.getSuperclass()) {
            for (Field field : kind.getDeclaredFields()) {
                if (field.getName().equals(name)) {
                    field.setAccessible(true);
                    return field.get(from);
                }
            }
        }
        throw new NoSuchFieldException(name + " in " + from.getClass().getName());
    }

    @Override
    public ErrorAction onPrepareError(IMixinConfig config, Throwable error, IMixinInfo mixin, ErrorAction action) {
        System.err.println("skipped patch " + said(mixin) + ": " + error.getMessage());
        return ErrorAction.NONE;
    }

    @Override
    public ErrorAction onApplyError(String target, Throwable error, IMixinInfo mixin, ErrorAction action) {
        failed = said(mixin);
        return ErrorAction.ERROR;
    }
}
