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
     * or a Minecraft object made without arguments. Final only: another field may be empty in a real one.
     */
    static void fill(Object object) throws ReflectiveOperationException {
        for (Class<?> type = object.getClass(); type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !Modifier.isFinal(field.getModifiers()) || field.getType().isPrimitive()) {
                    continue;
                }
                field.setAccessible(true);
                Object made = field.get(object) == null ? empty(field.getType()) : null;
                if (made != null) {
                    field.set(object, made);
                }
            }
        }
    }

    private static Object empty(Class<?> type) {
        for (Object collection : List.of(new HashMap<>(), new HashSet<>(), new ArrayList<>(), new ArrayDeque<>())) {
            if (type.isInstance(collection) && (type == Map.class || type == Set.class || java.util.Collection.class.isAssignableFrom(type))) {
                return collection;
            }
        }
        if (!type.getName().startsWith("net.minecraft.") || Modifier.isAbstract(type.getModifiers())) {
            return null;
        }
        try {
            Constructor<?> plain = type.getDeclaredConstructor();
            plain.setAccessible(true);
            return plain.newInstance();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null; // it needs more than that: left out, as before
        }
    }
}
