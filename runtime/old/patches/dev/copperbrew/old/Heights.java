package dev.copperbrew.old;

/** The heights, and the noise at the corners between which they lie, that the noise generators worked out, as {@code Patches} has them asked for; each thread its own. */
public final class Heights {
    private static final int SIZE = 1 << 13;
    private static final ThreadLocal<Heights> OWN = ThreadLocal.withInitial(Heights::new);

    private final Object[] keys = new Object[SIZE * 3];
    private final long[] columns = new long[SIZE];
    private final int[] heights = new int[SIZE];
    private final double[][] corners = new double[SIZE][];
    private int found;

    private Heights() {
    }

    private static int place(int x, int z, Object kind) {
        return (x * 31 + z * 1021 + System.identityHashCode(kind) * 7) & SIZE - 1;
    }

    private static long column(int x, int z) {
        return (long) x << 32 | z & 0xffffffffL;
    }

    /** Whether this height, or corner where there is no kind, is known; {@link #height} or {@link #corner} then gives it. */
    public static boolean known(Object generator, int x, int z, Object kind, Object random) {
        Heights own = OWN.get();
        int at = own.found = place(x, z, kind);
        return own.columns[at] == column(x, z) && own.keys[at * 3] == generator && own.keys[at * 3 + 1] == kind && own.keys[at * 3 + 2] == random;
    }

    public static int height() {
        Heights own = OWN.get();
        return own.heights[own.found];
    }

    /** Only ever read by the generator. */
    public static double[] corner() {
        Heights own = OWN.get();
        return own.corners[own.found];
    }

    public static double[] keep(double[] corner, Object generator, int x, int z, Object kind, Object random) {
        keep(0, generator, x, z, kind, random);
        return OWN.get().corners[place(x, z, kind)] = corner;
    }

    public static int keep(int height, Object generator, int x, int z, Object kind, Object random) {
        Heights own = OWN.get();
        int at = place(x, z, kind);
        own.keys[at * 3] = generator;
        own.keys[at * 3 + 1] = kind;
        own.keys[at * 3 + 2] = random;
        own.columns[at] = column(x, z);
        own.heights[at] = height;
        return height;
    }

    /** The check: what is kept comes back, for its own column, kind and world only. */
    public static void main(String[] args) {
        Object generator = new Object();
        boolean good = !known(generator, 5, -7, "a", null) && keep(63, generator, 5, -7, "a", null) == 63
                && known(generator, 5, -7, "a", null) && height() == 63
                && !known(generator, -7, 5, "a", null) && !known(generator, 5, -7, "b", null) && !known(new Object(), 5, -7, "a", null);
        double[] corner = {1};
        good &= !known(generator, 5, -7, null, null) && keep(corner, generator, 5, -7, null, null) == corner
                && known(generator, 5, -7, null, null) && corner() == corner;
        if (!good) {
            throw new AssertionError("heights are mixed up");
        }
        System.out.println("ok");
    }
}
