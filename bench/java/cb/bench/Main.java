package cb.bench;

import java.lang.reflect.Method;

/** Runs each named workload's static {@code run()} and prints its result, then its time. */
public final class Main {
    public static void main(String[] args) throws Exception {
        for (String name : args) {
            Method run = Class.forName(name.contains(".") ? name : "cb.bench." + name).getMethod("run");
            long start = System.nanoTime();
            String out;
            try {
                out = (String) run.invoke(null);
            } catch (Throwable t) {
                Throwable c = t.getCause() != null ? t.getCause() : t;
                out = "UNCAUGHT " + c.getClass().getName() + ": " + c.getMessage();
            }
            long ms = (System.nanoTime() - start) / 1_000_000;
            System.out.println("=== " + name);
            System.out.print(out.endsWith("\n") ? out : out + "\n");
            System.out.println("time_ms=" + ms);
        }
    }
}
