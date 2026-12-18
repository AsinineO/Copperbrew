package dev.copperbrew.fabric.game;

/** Objects made without running a constructor, for the bridge's stand-ins for Minecraft's server objects. */
final class Allocate {
    private Allocate() {
    }

    static <T> T instance(Class<T> type) throws ReflectiveOperationException {
        var field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        field.setAccessible(true);
        Object unsafe = field.get(null);
        return type.cast(unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, type));
    }
}
