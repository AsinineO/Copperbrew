package cb.bench;

import java.util.*;

/** HashMap, ArrayList, sorting, boxing: what mod code does most. */
public final class Colls {
    public static String run() {
        Map<Integer, Integer> map = new HashMap<>();
        for (int i = 0; i < 200_000; i++) map.put(i * 7, i);
        long hits = 0;
        for (int i = 0; i < 400_000; i++) {
            Integer v = map.get(i * 3);
            if (v != null) hits += v;
        }
        List<Integer> list = new ArrayList<>();
        long seed = 42;
        for (int i = 0; i < 200_000; i++) {
            seed = (seed * 6364136223846793005L + 1442695040888963407L);
            list.add((int) (seed >>> 33));
        }
        Collections.sort(list);
        long ordered = 0;
        for (int i = 0; i < list.size(); i += 1000) ordered += list.get(i);
        TreeMap<String, Integer> tree = new TreeMap<>();
        for (int i = 0; i < 20_000; i++) tree.put("k" + (i * 13 % 20_000), i);
        return "size=" + map.size() + "\nhits=" + hits + "\nordered=" + ordered + "\ntree_first=" + tree.firstKey() + "\ntree_last=" + tree.lastKey() + "\n";
    }
}
