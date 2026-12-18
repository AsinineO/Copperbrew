package dev.copperbrew.fabric;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A plain sampling profiler for one thread, written in Java so it runs the same on the JVM and in
 * Ristretto: every few milliseconds it takes the thread's stack and counts the method on top
 * (self), every method on the stack (total), and the first frame outside the JDK (which game or
 * mod code the time is spent for). Turned on with {@code -Dcopperbrew.profile=FILE}.
 */
final class Sampler implements Runnable {
    private final Thread target;
    private final int intervalMs;
    private volatile boolean running = true;
    private final Map<String, Integer> self = new HashMap<>();
    private final Map<String, Integer> total = new HashMap<>();
    private final Map<String, Integer> caller = new HashMap<>();
    private final Map<String, Integer> path = new HashMap<>();
    private int samples;
    private long sampleNanos;
    private Thread thread;

    private Sampler(Thread target, int intervalMs) {
        this.target = target;
        this.intervalMs = intervalMs;
    }

    /** Starts sampling the current thread if {@code copperbrew.profile} is set, else returns null. */
    static Sampler startIfAsked() {
        if (System.getProperty("copperbrew.profile") == null) {
            return null;
        }
        Sampler s = new Sampler(Thread.currentThread(), Integer.getInteger("copperbrew.profile.interval", 5));
        s.thread = new Thread(s, "copperbrew-sampler");
        s.thread.setDaemon(true);
        s.thread.start();
        return s;
    }

    @Override
    public void run() {
        while (running) {
            try {
                Thread.sleep(intervalMs);
            } catch (InterruptedException e) {
                return;
            }
            long t = System.nanoTime();
            StackTraceElement[] stack = target.getStackTrace();
            sampleNanos += System.nanoTime() - t;
            if (stack.length == 0) {
                continue;
            }
            samples++;
            self.merge(name(stack[0]), 1, Integer::sum);
            Set<String> seen = new HashSet<>();
            for (StackTraceElement e : stack) {
                String n = name(e);
                if (seen.add(n)) {
                    total.merge(n, 1, Integer::sum);
                }
            }
            for (StackTraceElement e : stack) {
                String cls = e.getClassName();
                if (!cls.startsWith("java.") && !cls.startsWith("jdk.") && !cls.startsWith("sun.")) {
                    caller.merge(name(e), 1, Integer::sum);
                    break;
                }
            }
            // The top three frames together: which call into the JDK is hot.
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(3, stack.length); i++) {
                sb.append(i == 0 ? "" : " <- ").append(name(stack[i]));
            }
            path.merge(sb.toString(), 1, Integer::sum);
        }
    }

    private static String name(StackTraceElement e) {
        return e.getClassName() + "." + e.getMethodName() + (e.isNativeMethod() ? " (native)" : "");
    }

    /** Stops and writes the profile. */
    void finish() {
        running = false;
        thread.interrupt();
        Path out = Path.of(System.getProperty("copperbrew.profile"));
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8))) {
            w.printf("%d samples every %d ms; taking them cost %d ms in all%n", samples, intervalMs,
                    sampleNanos / 1_000_000);
            table(w, "SELF (method on top of the stack)", self, 60);
            table(w, "TOTAL (method anywhere on the stack)", total, 120);
            table(w, "FIRST FRAME OUTSIDE THE JDK", caller, 60);
            table(w, "TOP THREE FRAMES", path, 60);
        } catch (IOException e) {
            CopperbrewLoader.warn("profile not written: " + e);
        }
    }

    private void table(PrintWriter w, String title, Map<String, Integer> counts, int limit) {
        w.println();
        w.println("== " + title);
        List<Map.Entry<String, Integer>> rows = new ArrayList<>(counts.entrySet());
        rows.sort((a, b) -> b.getValue() - a.getValue());
        for (Map.Entry<String, Integer> r : rows.subList(0, Math.min(limit, rows.size()))) {
            w.printf("%6d %5.1f%%  %s%n", r.getValue(), 100.0 * r.getValue() / Math.max(1, samples), r.getKey());
        }
    }
}
