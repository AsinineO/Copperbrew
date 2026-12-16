package cb.bench;

/** String concatenation (invokedynamic), StringBuilder, split, hashing, formatting. */
public final class Strs {
    public static String run() {
        long hash = 0;
        for (int i = 0; i < 100_000; i++) {
            String s = "item" + i + ":" + (i * 31) + "/" + (i % 7 == 0);
            hash = hash * 31 + s.hashCode();
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 50_000; i++) sb.append(i).append(',');
        String[] parts = sb.toString().split(",");
        long total = 0;
        for (String p : parts) total += Integer.parseInt(p);
        String upper = "minecraft:stone_bricks".toUpperCase().replace('_', ' ');
        String fmt = String.format("%05d|%.3f|%s|%x", 42, Math.PI, "copper", 255);
        return "hash=" + hash + "\nparts=" + parts.length + "\ntotal=" + total + "\nupper=" + upper + "\nfmt=" + fmt + "\n";
    }
}
