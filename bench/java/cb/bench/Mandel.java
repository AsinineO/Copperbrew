package cb.bench;

/** Floating-point arithmetic in tight loops. */
public final class Mandel {
    public static String run() {
        int size = 120, max = 200;
        long inside = 0, iters = 0;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                double cr = x * 3.0 / size - 2.0, ci = y * 2.4 / size - 1.2;
                double zr = 0, zi = 0;
                int i = 0;
                while (i < max && zr * zr + zi * zi <= 4.0) {
                    double t = zr * zr - zi * zi + cr;
                    zi = 2 * zr * zi + ci;
                    zr = t;
                    i++;
                }
                iters += i;
                if (i == max) inside++;
            }
        }
        return "inside=" + inside + "\niters=" + iters + "\n";
    }
}
