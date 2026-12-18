package dev.copperbrew.fabric;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;

/**
 * Writes every thread's stack to a file every few seconds, replacing the previous one, so that a
 * start that stops making progress shows where each thread was. Turned on with
 * {@code -Dcopperbrew.watchdog=FILE}; {@code copperbrew.watchdog.interval} sets the seconds (5).
 */
final class Watchdog implements Runnable {
    private final Path file;
    private final long intervalMs;

    private Watchdog(Path file, long intervalMs) {
        this.file = file;
        this.intervalMs = intervalMs;
    }

    static void startIfAsked() {
        String name = System.getProperty("copperbrew.watchdog");
        if (name == null) {
            return;
        }
        Thread t = new Thread(new Watchdog(Path.of(name), 1000L * Integer.getInteger("copperbrew.watchdog.interval", 5)),
                "copperbrew-watchdog");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void run() {
        long start = System.nanoTime();
        for (int dump = 1; ; dump++) {
            try {
                Thread.sleep(intervalMs);
            } catch (InterruptedException e) {
                return;
            }
            StringBuilder out = new StringBuilder();
            out.append("dump ").append(dump).append(" at ").append((System.nanoTime() - start) / 1_000_000)
                    .append(" ms\n");
            for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                Thread t = e.getKey();
                out.append("\n\"").append(t.getName()).append("\" ").append(t.getState()).append('\n');
                for (StackTraceElement frame : e.getValue()) {
                    out.append("    at ").append(frame).append('\n');
                }
            }
            try {
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.writeString(tmp, out, StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                return;
            }
        }
    }
}
