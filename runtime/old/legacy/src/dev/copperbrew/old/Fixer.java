package dev.copperbrew.old;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;

/** 26.3's own world upgrader ({@code dev.copperbrew.later.Fixes}), run beside a game whose Java is too old for it: one line asks, one answers.
 * It is a Minecraft of half a gigabyte and seldom asked once a world is open: started when needed, ended after a minute without a question. */
public final class Fixer {
    private Process beside;
    private BufferedReader in;
    private Writer out;
    private long used;
    private final int from;
    /** Its last answers: the same stacks and blocks are asked about again and again. */
    private final java.util.Map<String, String> answers = new java.util.LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<String, String> eldest) {
            return size() > 4096;
        }
    };

    /** Upgrades from the data version {@code from}. */
    public Fixer(int from) {
        this.from = from;
        Thread idle = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(20_000);
                } catch (InterruptedException e) {
                    return;
                }
                synchronized (this) {
                    if (beside != null && System.nanoTime() - used > 60_000_000_000L) {
                        beside.destroy();
                        beside = null;
                    }
                }
            }
        }, "upgrader's end");
        idle.setDaemon(true);
        idle.start();
    }

    private void start() throws IOException {
        if (beside == null || !beside.isAlive()) {
            beside = new ProcessBuilder(System.getProperty("copperbrew.later.java"), "-Xmx1g", "-XX:+UseCompactObjectHeaders", "-XX:+UseSerialGC", "-Xms16m", "-XX:TieredStopAtLevel=1", "-cp", System.getProperty("copperbrew.later"),
                    "dev.copperbrew.later.Fixes").redirectError(ProcessBuilder.Redirect.INHERIT).start(); // ends when this game does, with its input
            in = new BufferedReader(new InputStreamReader(beside.getInputStream(), StandardCharsets.UTF_8));
            out = new OutputStreamWriter(beside.getOutputStream(), StandardCharsets.UTF_8);
        }
        used = System.nanoTime();
    }

    /** {@code value} of this type as 26.3 writes it, in {@code what} ("snbt" or "json"); as it was if that fails. */
    public synchronized String fix(String what, String type, String value) {
        String asked = what + type + value;
        String known = answers.get(asked);
        if (known == null) {
            known = fixed(what, type, value);
            if (asked.length() < 2000) {
                answers.put(asked, known);
            }
        }
        return known;
    }

    private String fixed(String what, String type, String value) {
        try {
            start();
            out.write(what + "\t" + type + "\t" + from + "\t" + value.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r") + "\n");
            out.flush();
            String line = in.readLine();
            if (line == null || line.startsWith("-")) {
                System.err.println("Copperbrew: " + value + " stays as it is: " + (line == null ? "the upgrader stopped" : line.substring(1)));
                return value;
            }
            StringBuilder answer = new StringBuilder();
            for (int i = 1; i < line.length(); i++) {
                char c = line.charAt(i);
                answer.append(c != '\\' ? c : (c = line.charAt(++i)) == 'n' ? '\n' : c == 'r' ? '\r' : c);
            }
            return answer.toString();
        } catch (IOException e) {
            System.err.println("Copperbrew: " + value + " stays as it is: " + e);
            return value;
        }
    }
}
