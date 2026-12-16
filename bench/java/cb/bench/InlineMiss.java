package cb.bench;

import java.util.function.IntUnaryOperator;

/**
 * A call site that meets a receiver class only after its method was compiled: the JIT inlines
 * the class it profiled behind a type check, and every call with another class takes the miss
 * path. Ristretto patch 0005 is about this case. Results must match the JVM's.
 */
public final class InlineMiss {
    static long loop(IntUnaryOperator op, int n) {
        long s = 0;
        for (int i = 0; i < n; i++) s += op.applyAsInt(i);
        return s;
    }

    public static String run() {
        IntUnaryOperator p = x -> x + 1, q = x -> x + 2;
        long a = loop(p, 3_000);       // compiled while it has only seen p
        long b = loop(q, 100_000);     // q arrives
        long c = loop(q, 2_000_000);   // a long call with q only
        long d = loop(p, 2_000_000);   // and back to p
        return "a=" + a + "\nb=" + b + "\nc=" + c + "\nd=" + d + "\n";
    }
}
