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
     * folder, if there is one) and more such objects. Final only: another field may be empty in a real one.
     */
    static void fill(Object object, java.io.File folder) throws ReflectiveOperationException {
        for (Class<?> type = object.getClass(); type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !Modifier.isFinal(field.getModifiers()) || field.getType().isPrimitive()) {
                    continue;
                }
                field.setAccessible(true);
                Object made = field.get(object) == null
                        ? empty(field.getType(), object, folder == null ? null : new java.io.File(folder, field.getName() + ".json"), 2) : null;
                if (made != null) {
                    field.set(object, made);
                }
            }
        }
    }

    private static Object empty(Class<?> type, Object owner, java.io.File file, int deep) {
        for (Object collection : List.of(new HashMap<>(), new HashSet<>(), new ArrayList<>(), new ArrayDeque<>())) {
            if (type.isInstance(collection) && (type == Map.class || type == Set.class || java.util.Collection.class.isAssignableFrom(type))) {
                return collection;
            }
        }
        if (!type.getName().startsWith("net.minecraft.") || Modifier.isAbstract(type.getModifiers())) {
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
