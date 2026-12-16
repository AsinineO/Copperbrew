package cb.bench;

import java.util.*;

/** Records: equals, hashCode and toString come from ObjectMethods through invokedynamic. */
public final class Records {
    record Pos(int x, int y, int z) {}

    public static String run() {
        Set<Pos> set = new HashSet<>();
        for (int i = 0; i < 100_000; i++) set.add(new Pos(i % 100, i % 37, i % 11));
        boolean eq = new Pos(1, 2, 3).equals(new Pos(1, 2, 3));
        return "distinct=" + set.size() + "\nequal=" + eq + "\nstring=" + new Pos(1, 2, 3) + "\nhash=" + new Pos(1, 2, 3).hashCode() + "\n";
    }
}
