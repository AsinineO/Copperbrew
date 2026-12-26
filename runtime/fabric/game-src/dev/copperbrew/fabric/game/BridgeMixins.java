package dev.copperbrew.fabric.game;

import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * What mods' mixins added ({@code @Inject}) to one of Minecraft's methods that the bridge does not
 * run, as Horizon does its work: the added code is run by itself, in the mixins' order.
 */
final class BridgeMixins {
    private BridgeMixins() {
    }

    private static final Map<String, List<Method>> FOUND = new HashMap<>();
    private static final Set<Method> FAILED = new HashSet<>();

    /** Runs what was added to {@code method} of {@code declared}, its arguments found among {@code parts} by type. */
    static void run(Object target, Class<?> declared, String method, Object... parts) {
        for (Method added : FOUND.computeIfAbsent(declared.getName() + "." + method, k -> find(declared, method))) {
            Object[] values = new Object[added.getParameterCount()];
            for (int i = 0; i < values.length; i++) {
                Class<?> type = added.getParameterTypes()[i];
                if (type == CallbackInfo.class) {
                    values[i] = new CallbackInfo(method, true);
                } else {
                    for (Object part : parts) {
                        values[i] = values[i] == null && type.isInstance(part) ? part : values[i];
                    }
                }
            }
            try {
                added.invoke(target, values);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                if (FAILED.add(added)) {
                    System.err.println("Copperbrew: a mod's code added to " + declared.getSimpleName() + "." + method + " failed (logged once): "
                            + added.getName() + ": " + (e.getCause() == null ? e : e.getCause()));
                    StackTraceElement[] where = (e.getCause() == null ? e : e.getCause()).getStackTrace();
                    for (int i = 0; i < Math.min(where.length, 12); i++) {
                        System.err.println("    at " + where[i]);
                    }
                }
            }
        }
    }

    private static List<Method> find(Class<?> declared, String method) {
        List<Method> out = new ArrayList<>();
        Map<String, Set<String>> read = new HashMap<>();
        try {
            for (Method added : declared.getDeclaredMethods()) {
                String mixin = mixin(added);
                // Fabric's own lifecycle events are BridgeTicks' to fire.
                if (mixin == null || !takesCallback(added) || mixin.startsWith("net.fabricmc.fabric.mixin.event.lifecycle.")) {
                    continue;
                }
                // Mixin's own name for it, "handler$abc123$modid$name", ends in the name the mod gave.
                String name = added.getName().substring(added.getName().lastIndexOf('$') + 1);
                if (read.computeIfAbsent(mixin, m -> injected(declared.getClassLoader(), m, method)).contains(name)) {
                    added.setAccessible(true);
                    out.add(added);
                }
            }
        } catch (RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: what mods added to " + declared.getSimpleName() + " not read: " + e);
        }
        if (!out.isEmpty()) {
            System.err.println("Copperbrew: added to " + declared.getSimpleName() + "." + method + ": "
                    + String.join(", ", out.stream().map(Method::getName).toList()));
        }
        return out;
    }

    /** One that wants a value the bridge has none for (a primitive, a local) is left out. */
    private static boolean takesCallback(Method added) {
        boolean callback = false;
        for (Class<?> type : added.getParameterTypes()) {
            if (type.isPrimitive() || callback) {
                return false;
            }
            callback = type == CallbackInfo.class;
        }
        return callback;
    }

    /** The mixin a method came from, as Mixin notes on each it merged. */
    private static String mixin(Method added) {
        for (Annotation one : added.getAnnotations()) {
            if (one.annotationType().getSimpleName().equals("MixinMerged")) {
                try {
                    Method name = one.annotationType().getMethod("mixin");
                    name.setAccessible(true);
                    return (String) name.invoke(one);
                } catch (ReflectiveOperationException e) {
                    return null;
                }
            }
        }
        return null;
    }

    /** The names of a mixin's methods that are injected into {@code method}. */
    private static Set<String> injected(ClassLoader loader, String mixin, String method) {
        Set<String> names = new HashSet<>();
        try (InputStream in = loader.getResourceAsStream(mixin.replace('.', '/') + ".class")) {
            if (in == null) {
                return names;
            }
            new ClassReader(in.readAllBytes()).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(String type, boolean visible) {
                            return !type.endsWith("/injection/Inject;") ? null : new AnnotationVisitor(Opcodes.ASM9) {
                                @Override
                                public AnnotationVisitor visitArray(String key) {
                                    return !key.equals("method") ? null : new AnnotationVisitor(Opcodes.ASM9) {
                                        @Override
                                        public void visit(String none, Object value) {
                                            // "tick", "tick()V" or "Lnet/minecraft/client/Minecraft;tick()V"
                                            String plain = value.toString().split("\\(")[0];
                                            if (plain.substring(plain.lastIndexOf(';') + 1).equals(method)) {
                                                names.add(name);
                                            }
                                        }
                                    };
                                }
                            };
                        }
                    };
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (java.io.IOException | RuntimeException e) {
            System.err.println("Copperbrew: " + mixin + " not read: " + e);
        }
        return names;
    }
}
