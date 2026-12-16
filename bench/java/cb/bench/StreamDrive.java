package cb.bench;

import java.util.stream.IntStream;

/**
 * Stream pipelines run a few times each: the JDK's loop that drives a stream is called too rarely
 * to be compiled, while the lambdas and sinks it calls are compiled, so every element crosses from
 * the interpreter into compiled code. Ristretto patches 0004 to 0006 are about this cost.
 */
public final class StreamDrive {
    public static String run() {
        long sum = 0, evens = 0, squares = 0;
        for (int round = 0; round < 3; round++) {
            sum += IntStream.range(0, 500_000).sum();
            evens += IntStream.range(0, 500_000).filter(i -> (i & 1) == 0).map(i -> i * 3).sum();
            squares += IntStream.range(0, 200_000).mapToLong(i -> (long) i * i).filter(v -> v % 7 == 1).count();
        }
        return "sum=" + sum + "\nevens=" + evens + "\nsquares=" + squares + "\n";
    }
}
