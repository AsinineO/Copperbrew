package cb.bench;

import java.util.*;
import java.util.stream.*;

/** Lambdas and streams: invokedynamic and LambdaMetafactory. */
public final class Streams {
    public static String run() {
        long a = IntStream.range(0, 1_000_000).filter(i -> i % 3 == 0).mapToLong(i -> i * 2L).sum();
        List<String> words = new ArrayList<>();
        for (int i = 0; i < 50_000; i++) words.add("w" + (i % 977));
        Map<Integer, Long> byLen = words.stream().collect(Collectors.groupingBy(String::length, TreeMap::new, Collectors.counting()));
        int captured = 7;
        Runnable[] rs = new Runnable[3];
        int[] box = {0};
        for (int i = 0; i < 3; i++) { final int k = i; rs[i] = () -> box[0] += k * captured; }
        for (Runnable r : rs) r.run();
        Optional<String> longest = words.stream().max(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()));
        return "sum=" + a + "\nbylen=" + byLen + "\ncaptured=" + box[0] + "\nlongest=" + longest.orElse("") + "\n";
    }
}
