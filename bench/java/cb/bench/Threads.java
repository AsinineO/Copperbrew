package cb.bench;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Thread pools, futures, locks and atomics, as mods with worker threads use them. */
public final class Threads {
    static int locked = 0;

    public static String run() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<Long>> parts = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            final int from = t * 250_000;
            parts.add(pool.submit(() -> { long s = 0; for (int i = from; i < from + 250_000; i++) s += i; return s; }));
        }
        long total = 0;
        for (Future<Long> f : parts) total += f.get();
        AtomicLong atomic = new AtomicLong();
        Object lock = new Object();
        CountDownLatch done = new CountDownLatch(4);
        for (int t = 0; t < 4; t++) {
            pool.execute(() -> {
                for (int i = 0; i < 20_000; i++) { atomic.incrementAndGet(); synchronized (lock) { locked++; } }
                done.countDown();
            });
        }
        done.await();
        CompletableFuture<Integer> cf = CompletableFuture.supplyAsync(() -> 20, pool).thenApply(x -> x + 22);
        int answer = cf.get();
        pool.shutdown();
        boolean stopped = pool.awaitTermination(10, TimeUnit.SECONDS);
        return "total=" + total + "\natomic=" + atomic.get() + "\nlocked=" + locked + "\nanswer=" + answer + "\nstopped=" + stopped + "\n";
    }
}
