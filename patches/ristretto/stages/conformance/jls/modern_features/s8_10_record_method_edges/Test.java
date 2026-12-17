import java.util.*;

/** Record equals, hashCode and toString edge cases: every primitive type, -0.0 and NaN, nulls,
 *  arrays, nested and empty records, local records, and records of different classes. */
public class Test {
    record AllTypes(boolean z, byte b, short s, char c, int i, long l, float f, double d, String str, Object o) {}
    record Empty() {}
    record Pair(Object a, Object b) {}
    record Floats(float f, double d) {}
    record Holder(int[] values) {}
    record Other(Object a, Object b) {}

    public static String run() {
        StringBuilder out = new StringBuilder();
        AllTypes a = new AllTypes(true, (byte) -7, (short) 300, 'x', -42, 1L << 40, 1.5f, -2.25, "copper", null);
        AllTypes b = new AllTypes(true, (byte) -7, (short) 300, 'x', -42, 1L << 40, 1.5f, -2.25, "copper", null);
        out.append("all_string=").append(a).append('\n');
        out.append("all_hash=").append(a.hashCode()).append('\n');
        out.append("all_equal=").append(a.equals(b)).append('\n');
        out.append("all_vs_null=").append(a.equals(null)).append('\n');
        out.append("empty=").append(new Empty()).append('|').append(new Empty().hashCode()).append('|').append(new Empty().equals(new Empty())).append('\n');
        Floats zero = new Floats(0.0f, 0.0), negZero = new Floats(-0.0f, -0.0);
        out.append("zero_vs_neg_zero=").append(zero.equals(negZero)).append('|').append(zero.hashCode()).append('|').append(negZero.hashCode()).append('\n');
        Floats nan1 = new Floats(Float.NaN, Double.NaN), nan2 = new Floats(Float.intBitsToFloat(0x7fc00001), Double.longBitsToDouble(0x7ff8000000000001L));
        out.append("nan_equal=").append(nan1.equals(nan2)).append('|').append(nan1.hashCode()).append('|').append(nan2.hashCode()).append('\n');
        out.append("nan_string=").append(nan1).append('\n');
        out.append("pair_nulls=").append(new Pair(null, null)).append('|').append(new Pair(null, null).hashCode()).append('|').append(new Pair(null, null).equals(new Pair(null, null))).append('\n');
        out.append("pair_nested=").append(new Pair(new Pair(1, "x"), List.of(1, 2))).append('\n');
        out.append("pair_vs_other_class=").append(new Pair(1, 2).equals(new Other(1, 2))).append('\n');
        int[] arr = {1, 2, 3};
        out.append("array_same=").append(new Holder(arr).equals(new Holder(arr))).append('|').append(new Holder(arr).equals(new Holder(new int[] {1, 2, 3}))).append('\n');
        record Local(int n, String s) {}
        out.append("local=").append(new Local(5, "five")).append('|').append(new Local(5, "five").hashCode()).append('\n');
        Map<Pair, Integer> map = new HashMap<>();
        for (int i = 0; i < 1000; i++) map.merge(new Pair(i % 37, "k" + (i % 11)), 1, Integer::sum);
        out.append("map_size=").append(map.size()).append('|').append(map.get(new Pair(3, "k3"))).append('\n');
        return out.toString();
    }

    public static void main(String[] args) throws Exception {
        StringBuilder ascii = new StringBuilder();
        for (char c : run().toCharArray()) {
            if (c == '\n' || (c >= 32 && c < 127)) ascii.append(c);
            else ascii.append(String.format("\\u%04x", (int) c));
        }
        System.out.print(ascii);
    }
}
