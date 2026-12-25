package dev.copperbrew.old.game;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * The game's two threads: the client's, which draws, and the server's, by which the mods tell the sides
 * apart. Only one runs at a time: a call to the other side waits for it, and does what that side asks meanwhile.
 */
final class Sides {
    private Sides() {
    }

    static Thread client;
    static Thread server;
    private static final BlockingQueue<Runnable> FOR_CLIENT = new LinkedBlockingQueue<>();
    private static final BlockingQueue<Runnable> FOR_SERVER = new LinkedBlockingQueue<>();
    private static volatile boolean over;

    static <T> T onClient(Callable<T> what) {
        return run(client, FOR_SERVER, FOR_CLIENT, what);
    }

    static <T> T onServer(Callable<T> what) {
        return run(server, FOR_CLIENT, FOR_SERVER, what);
    }

    @SuppressWarnings("unchecked")
    private static <T> T run(Thread there, BlockingQueue<Runnable> mine, BlockingQueue<Runnable> theirs, Callable<T> what) {
        Object[] result = new Object[1];
        Throwable[] failed = new Throwable[1];
        boolean[] done = new boolean[1];
        try {
            if (Thread.currentThread() == there) {
                return what.call();
            }
            theirs.add(() -> {
                try {
                    result[0] = what.call();
                } catch (Throwable e) {
                    failed[0] = e;
                }
                mine.add(() -> done[0] = true);
            });
            while (!done[0]) {
                mine.take().run();
            }
        } catch (Exception e) {
            failed[0] = e;
        }
        if (failed[0] instanceof RuntimeException) {
            throw (RuntimeException) failed[0];
        }
        if (failed[0] instanceof Error) {
            throw (Error) failed[0];
        }
        if (failed[0] != null) {
            throw new IllegalStateException(failed[0]);
        }
        return (T) result[0];
    }

    /** The client's thread serves the server's calls until {@link #end}. */
    static void serveClient() throws InterruptedException {
        while (!over) {
            FOR_CLIENT.take().run();
        }
    }

    static void end() {
        FOR_CLIENT.add(() -> over = true);
    }
}
