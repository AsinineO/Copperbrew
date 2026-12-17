import java.io.Serializable;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.function.*;

/**
 * Correctness workload for lambdas and method references: identity, captured values of every
 * type, each kind of method reference, the boxing, unboxing, widening and casts between an
 * interface method and its target, and the cases the JDK links in its own special ways
 * (serializable lambdas, marker interfaces, protected targets). Compared line by line with the
 * real JVM; Ristretto patch 0007 links most of these call sites itself.
 */
public class Test {
    interface Maker { Supplier<String> make(); }

    interface Shapes {
        static IntUnaryOperator twice() { return x -> x * 2; }
        default Function<String, String> exclaim() { return s -> s + "!"; }
    }

    static final class ShapesImpl implements Shapes { }

    final class Inner {
        final int base;
        Inner() { this.base = seed + 1; }
    }

    static final class Nested {
        static int viaOuterPrivate(int x) { return secret(x); }
        static IntUnaryOperator ref() { return Test::secret; }
    }

    static final class Listish extends AbstractList<Integer> {
        final List<Integer> items = new ArrayList<>(List.of(1, 2, 3, 4, 5));
        public Integer get(int i) { return items.get(i); }
        public int size() { return items.size(); }
        public Integer remove(int i) { return items.remove(i); }
        int cut() {
            BiConsumer<Integer, Integer> range = this::removeRange;
            range.accept(1, 3);
            return size();
        }
    }

    static final Runnable STATIC_INIT;
    static int staticCounter;
    static { STATIC_INIT = () -> staticCounter += 7; }

    private final int seed = 41;

    private static int secret(int x) { return x * 3 + 1; }
    private int instanceHelper(int x) { return x + seed; }

    static Supplier<String> constant() { return () -> "same"; }
    static IntSupplier capturing(int v) { return () -> v; }

    public static String run() {
        StringBuilder out = new StringBuilder();
        new Test().cases(out);
        return out.toString();
    }

    private static void line(StringBuilder out, String name, Object value) {
        out.append(name).append('=').append(value).append('\n');
    }

    private void cases(StringBuilder out) {
        // Identity: a non-capturing call site returns one instance; capturing ones new instances.
        line(out, "constant_same", constant() == constant());
        line(out, "capturing_distinct", capturing(1) != capturing(1));
        Maker maker = () -> () -> "inner";
        line(out, "nested_lambda", maker.make().get());

        // Captured values of every type.
        boolean z = true; byte b = -7; short sh = -300; char c = 'q'; int i = -123456;
        long l = 1L << 40; float f = 1.5f; double d = -2.25; String s = "str"; int[] arr = {3, 4};
        Supplier<String> all = () -> z + "," + b + "," + sh + "," + c + "," + i + "," + l + ","
                + f + "," + d + "," + s + "," + arr[1];
        line(out, "captured_all", all.get());
        line(out, "captured_fields", all.getClass().getDeclaredFields().length);
        LongSupplier wide = () -> l + i;
        DoubleSupplier dbl = () -> d * f;
        line(out, "captured_long", wide.getAsLong());
        line(out, "captured_double", dbl.getAsDouble());

        // Method references: static, virtual, bound, interface, constructor.
        Function<String, Integer> parse = Integer::parseInt;
        ToIntFunction<String> parseInt = Integer::parseInt;
        Function<String, Integer> length = String::length;
        BinaryOperator<String> concat = String::concat;
        IntFunction<Character> charAt = "abcdef"::charAt;
        IntUnaryOperator charAtInt = "abcdef"::charAt;
        ToIntFunction<List<String>> size = List::size;
        Predicate<Collection<?>> empty = Collection::isEmpty;
        Supplier<List<String>> newList = ArrayList::new;
        Function<String, StringBuilder> newBuilder = StringBuilder::new;
        IntFunction<int[]> newArray = int[]::new;
        Supplier<Inner> newInner = Inner::new;
        line(out, "static_ref", parse.apply("42") + parseInt.applyAsInt("-5"));
        line(out, "virtual_ref", length.apply("hello") + concat.apply("a", "b"));
        line(out, "bound_ref", charAt.apply(2) + "," + charAtInt.applyAsInt(3));
        line(out, "interface_ref", size.applyAsInt(List.of("x", "y")) + "," + empty.test(Set.of()));
        List<String> fresh = newList.get();
        fresh.add("one");
        line(out, "constructor_ref", fresh + "," + newBuilder.apply("sb").reverse() + ","
                + newArray.apply(4).length + "," + newInner.get().base);
        line(out, "private_ref", ((IntUnaryOperator) this::instanceHelper).applyAsInt(1) + ","
                + ((IntUnaryOperator) Test::secret).applyAsInt(2));
        line(out, "nestmate_ref", Nested.viaOuterPrivate(5) + "," + Nested.ref().applyAsInt(6));

        // Conversions between the interface method and its target.
        IntToDoubleFunction sqrt = Math::sqrt;                         // int -> double
        ToLongFunction<String> lengthLong = String::length;            // int -> long result
        ToIntFunction<Integer> abs = Math::abs;                        // Integer -> int
        ToIntFunction<Character> numeric = Character::getNumericValue; // Character -> char
        Function<Character, Boolean> upper = Character::isUpperCase;   // char, boolean boxed
        BiFunction<String, Integer, Character> at = String::charAt;    // casts, unbox, box char
        ToDoubleFunction<Integer> asDouble = Integer::doubleValue;     // receiver cast
        LongBinaryOperator sum = Long::sum;
        DoubleBinaryOperator max = Math::max;
        Comparator<String> order = String::compareTo;
        ToIntFunction<int[]> hash = Arrays::hashCode;                  // array cast
        Function<Object, String> valueOf = String::valueOf;
        line(out, "widen", sqrt.applyAsDouble(16) + "," + lengthLong.applyAsLong("four"));
        line(out, "unbox", abs.applyAsInt(-9) + "," + numeric.applyAsInt('7') + "," + upper.apply('Q'));
        line(out, "box_char", at.apply("xyz", 1) + "," + asDouble.applyAsDouble(3));
        line(out, "long_double", sum.applyAsLong(1L << 33, 5) + "," + max.applyAsDouble(-1.5, 0.5));
        line(out, "compare", Integer.signum(order.compare("b", "a")) + "," + hash.applyAsInt(new int[]{1, 2}));
        line(out, "value_of", valueOf.apply(null) + "," + valueOf.apply(12));

        // Results dropped when the interface method returns void.
        List<String> sink = new ArrayList<>();
        Consumer<String> add = sink::add;            // boolean dropped
        StringBuilder sb = new StringBuilder();
        Consumer<String> append = sb::append;        // StringBuilder dropped
        LongConsumer ignore = Long::bitCount;        // int dropped
        add.accept("p");
        append.accept("q");
        ignore.accept(255L);
        Runnable clear = sink::clear;
        line(out, "void_results", sink + "," + sb);
        clear.run();
        line(out, "after_clear", sink.size());

        // Default and static interface methods, lambdas made inside interfaces and initializers.
        Function<Integer, Integer> inc = x -> x + 1;
        line(out, "default_methods", inc.andThen(x -> x * 10).compose((Integer x) -> x - 3).apply(5));
        line(out, "interface_static", Shapes.twice().applyAsInt(21) + "," + new ShapesImpl().exclaim().apply("hi"));
        STATIC_INIT.run();
        line(out, "static_init", staticCounter);

        // Exceptions thrown inside a lambda reach the caller.
        Supplier<String> thrower = () -> { throw new IllegalStateException("from lambda"); };
        try {
            thrower.get();
            line(out, "throws", "no");
        } catch (IllegalStateException e) {
            line(out, "throws", e.getMessage());
        }
        // A wrong type through a raw interface fails the cast inside the lambda class.
        @SuppressWarnings({"rawtypes", "unchecked"})
        Function raw = (Function<String, Integer>) String::length;
        try {
            raw.apply(5);
            line(out, "bad_cast", "no");
        } catch (ClassCastException e) {
            line(out, "bad_cast", "ClassCastException");
        }

        // What the lambda's class looks like.
        Runnable r = () -> { };
        Class<?> k = r.getClass();
        line(out, "class_shape", k.getName().contains("$$Lambda") + "," + k.isSynthetic() + ","
                + k.isHidden() + "," + Modifier.isFinal(k.getModifiers()) + ","
                + Arrays.toString(k.getInterfaces()) + "," + k.getSuperclass().getName() + ","
                + (k.getNestHost() == Test.class));

        // Call sites the JDK links its own way: serializable, marker interface, protected target.
        Runnable serial = (Runnable & Serializable) () -> staticCounter++;
        serial.run();
        Runnable marked = (Runnable & Cloneable) () -> staticCounter++;
        marked.run();
        line(out, "special_sites", (serial instanceof Serializable) + "," + (marked instanceof Cloneable)
                + "," + staticCounter + "," + new Listish().cut());

        // Many captured values of mixed sizes, and lambdas creating lambdas.
        long big = 9_000_000_000L;
        double half = 0.5;
        IntFunction<LongSupplier> layered = n -> () -> big * n + (long) (half * n) + i + c;
        line(out, "layered", layered.apply(3).getAsLong());
        long total = 0;
        for (int n = 0; n < 1000; n++) {
            final int k2 = n;
            IntSupplier each = () -> k2 * 2;
            total += each.getAsInt();
        }
        line(out, "loop_total", total);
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
