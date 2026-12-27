package dev.copperbrew.fabric.game;

import java.lang.reflect.Field;

/**
 * Forge and NeoForge tell mods which side they are on by the running thread's group. The bridge has one
 * thread for both, so its group changes with the work.
 */
final class Sides {
    private Sides() {
    }

    private static ThreadGroup server, client;
    private static sun.misc.Unsafe unsafe;
    /** What holds the thread's group, and where in it; null on Fabric, which has no such question. */
    private static Object holder;
    private static long at;

    /** For the calling thread, from here on. */
    static void begin() {
        for (String name : new String[] {"net.neoforged.fml.util.thread.SidedThreadGroups", "net.minecraftforge.fml.util.thread.SidedThreadGroups",
                "net.minecraftforge.fml.common.thread.SidedThreadGroups"}) {
            try {
                Class<?> groups = Class.forName(name);
                server = (ThreadGroup) groups.getField("SERVER").get(null);
                client = (ThreadGroup) groups.getField("CLIENT").get(null);
                Field the = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
                the.setAccessible(true);
                unsafe = (sun.misc.Unsafe) the.get(null);
                Object in = Thread.currentThread();
                Field group;
                try {
                    group = Thread.class.getDeclaredField("group"); // Java 8
                } catch (NoSuchFieldException newer) {
                    Field fields = Thread.class.getDeclaredField("holder");
                    in = unsafe.getObject(in, unsafe.objectFieldOffset(fields));
                    group = fields.getType().getDeclaredField("group");
                }
                at = unsafe.objectFieldOffset(group);
                holder = in;
                client(false);
                if (Thread.currentThread().getThreadGroup() != server) {
                    throw new IllegalStateException("the thread's group did not change");
                }
                return;
            } catch (ClassNotFoundException another) {
                // Another loader.
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                holder = null;
                System.err.println("Copperbrew: mods asking which side runs always hear the client: " + e);
                return;
            }
        }
    }

    /** Says which side runs from now on; answers what it was. */
    static boolean client(boolean now) {
        if (holder == null) {
            return now;
        }
        boolean was = unsafe.getObject(holder, at) == client;
        unsafe.putObject(holder, at, now ? client : server);
        return was;
    }
}
