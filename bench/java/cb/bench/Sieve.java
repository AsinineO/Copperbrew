package cb.bench;

/** Integer loops and array access: raw bytecode dispatch. */
public final class Sieve {
    public static String run() {
        int n = 2_000_000;
        boolean[] composite = new boolean[n + 1];
        int count = 0;
        long sum = 0;
        for (int i = 2; i <= n; i++) {
            if (!composite[i]) {
                count++;
                sum += i;
                for (long j = (long) i * i; j <= n; j += i) composite[(int) j] = true;
            }
        }
        return "primes=" + count + "\nsum=" + sum + "\n";
    }
}
