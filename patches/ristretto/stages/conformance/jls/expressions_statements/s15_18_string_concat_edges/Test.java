/** String concatenation edge cases: lone surrogates, surrogate pairs split across arguments,
 *  nulls, every primitive type, float and double formatting, and objects whose toString is null. */
public class Test {
    static final class NullString { @Override public String toString() { return null; } }
    static final class Named { final String n; Named(String n) { this.n = n; } @Override public String toString() { return "<" + n + ">"; } }

    static String codes(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) b.append(Integer.toHexString(s.charAt(i))).append(' ');
        return b.toString().trim();
    }

    public static String run() {
        StringBuilder out = new StringBuilder();
        char high = '\uD83D', low = '\uDE00';
        String lone = "a" + high + "b";
        out.append("lone_high=").append(codes(lone)).append('\n');
        String pair = "" + high + low;
        out.append("pair_from_chars=").append(codes(pair)).append('|').append(pair.codePointAt(0)).append('\n');
        String loneString = String.valueOf(new char[] {'x', '\uDC00'});
        out.append("lone_in_string_arg=").append(codes("[" + loneString + "]")).append('\n');
        String nul = null;
        Object nulObj = null;
        out.append("nulls=").append("s=" + nul + ",o=" + nulObj + ",ts=" + new NullString()).append('\n');
        out.append("prims=").append("" + true + false + (byte) -5 + (short) 300 + 'q' + 7 + -8L + 1.0f + 2.5 + Long.MIN_VALUE + Integer.MIN_VALUE).append('\n');
        out.append("floats=").append("" + 1e7f + "|" + 1e-4f + "|" + Float.NaN + "|" + Float.POSITIVE_INFINITY + "|" + -0.0f + "|" + 0.1f).append('\n');
        out.append("doubles=").append("" + 1e7 + "|" + 1e-4 + "|" + Double.NaN + "|" + -0.0 + "|" + 0.1 + "|" + (0.1 + 0.2) + "|" + Double.MIN_VALUE).append('\n');
        out.append("objects=").append("" + new Named("x") + new Named("é") + new int[0].length + java.util.List.of(1, 2)).append('\n');
        out.append("constants=").append("tab\there \u0001 and \u0002 " + 42).append('\n');
        out.append("unicode=").append("café 中文 " + "😀" + 1).append('\n');
        out.append("empty=").append("[" + "" + "]").append('\n');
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
