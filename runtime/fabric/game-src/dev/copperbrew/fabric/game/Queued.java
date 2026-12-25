package dev.copperbrew.fabric.game;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Loading work done one piece after another on the calling thread, each piece once what asked for it
 * is done, as Minecraft's own executors have it: Fabric's API counts on nothing running at once.
 */
final class Queued {
    private Queued() {
    }

    static <T> T run(Function<Executor, CompletableFuture<T>> loading) {
        var waiting = new LinkedBlockingQueue<Runnable>();
        CompletableFuture<T> done = loading.apply(waiting::add);
        while (!done.isDone()) {
            try {
                Runnable next = waiting.poll(100, TimeUnit.MILLISECONDS); // another thread may still add some
                if (next != null) {
                    next.run();
                }
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        return done.join();
    }
}
