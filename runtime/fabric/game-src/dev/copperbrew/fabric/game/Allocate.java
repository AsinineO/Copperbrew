package dev.copperbrew.fabric.game;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Objects made without running a constructor, for the bridge's stand-ins for Minecraft's objects. */
final class Allocate {
    private Allocate() {
    }

    static <T> T instance(Class<T> type) throws ReflectiveOperationException {
        var field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        field.setAccessible(true);
        Object unsafe = field.get(null);
        return type.cast(unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, type));
    }

    /**
     * Gives the final fields such an object still lacks what an empty one starts with: a collection,
     * or a Minecraft object made from nothing but the object itself, a file (one per field, in the
     * folder, if there is one) and more such objects. Final only: another field may be empty in a real one;
     * but a mod's field in a class of Minecraft's (a mixin's) starts as the mod says there, which is most
     * often an empty one too.
     */
    static void fill(Object object, java.io.File folder) throws ReflectiveOperationException {
        for (Class<?> type = object.getClass(); type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                boolean mods = mods(type, field);
                if (Modifier.isStatic(field.getModifiers()) || !Modifier.isFinal(field.getModifiers()) && !mods || field.getType().isPrimitive()) {
                    continue;
                }
                field.setAccessible(true);
                if (mods && field.get(object) == null && !field.getType().isInterface() && !Modifier.isAbstract(field.getType().getModifiers())) {
                    try {
                        Constructor<?> plain = field.getType().getDeclaredConstructor();
                        plain.setAccessible(true);
                        field.set(object, plain.newInstance());
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                        // it needs more than that: the mod may give it later
                    }
                    continue;
                }
                Object made = field.get(object) == null
                        ? empty(field.getType(), object, folder == null ? null : new java.io.File(folder, field.getName() + ".json"), 2) : null;
                if (made != null) {
                    field.set(object, made);
                }
            }
        }
    }

    /** Whether a mixin put the field in Minecraft's class: it is of the mod's own type, or named as mixins' are ({@code modid$name}) and a collection. */
    private static boolean mods(Class<?> in, Field field) {
        String type = field.getType().getName();
        return in.getName().startsWith("net.minecraft.") && (field.getName().indexOf('$') > 0 && type.startsWith("java.util.")
                || !field.getType().isPrimitive() && !field.getType().isArray() && java.util.stream.Stream.of("net.minecraft.", "com.mojang.", "java.", "javax.", "it.unimi.", "org.joml.",
                        "org.slf4j.", "com.google.", "io.netty.", "org.apache.", "org.lwjgl.").noneMatch(type::startsWith));
    }

    /** A service that knows nothing: no result, an empty one where the method promises one. */
    static Object nothing(Class<?> type) {
        return java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (self, method, with) -> {
            Class<?> back = method.getReturnType();
            return switch (method.getName()) {
                case "equals" -> self == with[0];
                case "hashCode" -> System.identityHashCode(self);
                case "toString" -> "no " + type.getSimpleName();
                default -> back == java.util.Optional.class ? java.util.Optional.empty()
                        : back == Map.class ? Map.of() : back == Set.class ? Set.of()
                        : back == List.class || back == java.util.Collection.class ? List.of()
                        : back.isPrimitive() && back != void.class ? java.lang.reflect.Array.get(java.lang.reflect.Array.newInstance(back, 1), 0) : null;
            };
        });
    }

    private static Object empty(Class<?> type, Object owner, java.io.File file, int deep) {
        for (Object collection : List.of(new HashMap<>(), new HashSet<>(), new ArrayList<>(), new ArrayDeque<>())) {
            if (type.isInstance(collection) && (type == Map.class || type == Set.class || java.util.Collection.class.isAssignableFrom(type))) {
                return collection;
            }
        }
        if (type == long[].class) {
            return new long[100]; // the times of the last hundred ticks, the only such field there is
        }
        if (type == net.minecraft.util.RandomSource.class) {
            return net.minecraft.util.RandomSource.create();
        }
        if (type == java.util.UUID.class) {
            return java.util.UUID.randomUUID();
        }
        if (deep < 2 && type.isInterface() && (type.getName().startsWith("net.minecraft.") || type.getName().startsWith("com.mojang.authlib."))) {
            return nothing(type); // a service of a real server's: here it finds nobody
        }
        if (!type.getName().startsWith("net.minecraft.") && !type.getName().startsWith("it.unimi.dsi.fastutil.") || Modifier.isAbstract(type.getModifiers())) {
            return null;
        }
        Constructor<?>[] ways = type.getDeclaredConstructors();
        java.util.Arrays.sort(ways, java.util.Comparator.comparingInt(Constructor::getParameterCount));
        for (Constructor<?> way : ways) {
            Class<?>[] wants = way.getParameterTypes();
            Object[] with = new Object[wants.length];
            boolean all = deep > 0;
            for (int i = 0; i < wants.length && all; i++) {
                with[i] = wants[i].isInstance(owner) ? owner : wants[i] == java.io.File.class ? file
                        : wants[i].isPrimitive() ? null : empty(wants[i], owner, file, deep - 1);
                all = with[i] != null;
            }
            if (all) {
                try {
                    way.setAccessible(true);
                    return way.newInstance(with);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    // it needs more than that: left out
                }
            }
        }
        return null;
    }
}
