import java.lang.reflect.*;
import java.util.*;

/**
 * Correctness workload for core reflection: `Method.invoke`, `Constructor.newInstance` and
 * `Field` get/set, with the argument conversions, dispatch and exceptions their documentation
 * specifies. Compared line by line with the real JVM, with and without
 * `-Djdk.reflect.useNativeAccessorOnly=true` (Ristretto's native accessors).
 */
public class Test {
    public interface Shape { String name(); default String describe() { return "shape:" + name(); } }

    public static class Base implements Shape {
        public int count = 3;
        public static long total = 10L;
        public final String label;
        private double secret = 1.25;
        public Base() { this("base"); }
        public Base(String label) { this.label = label; }
        public String name() { return "base"; }
        public String hello(String who) { return "hello " + who + " from " + name(); }
        private String hidden(int x) { return "hidden" + x; }
        public static int add(int a, int b) { return a + b; }
        public static long widen(long a, double b) { return a + (long) b; }
        public static String join(String... parts) { return String.join("+", parts); }
        public static void fail(String message) { throw new IllegalStateException(message); }
        public static Object echo(Object o) { return o; }
        public static char next(char c) { return (char) (c + 1); }
        public static boolean not(boolean b) { return !b; }
        public static int[] array(int n) { return new int[n]; }
    }

    public static final class Derived extends Base {
        public byte small = 7;
        public char letter = 'k';
        public short mid = 300;
        public float ratio = 0.5f;
        public boolean flag = true;
        public Object any = "any";
        public Derived() { super("derived"); }
        @Override public String name() { return "derived"; }
    }

    public abstract static class Abstract { public Abstract() { } }

    /** Records which of the classes below have run their static initializers. */
    static final StringBuilder INIT_LOG = new StringBuilder();
    public static final class LazyStatic { static { INIT_LOG.append("LazyStatic;"); } public static String get() { return INIT_LOG.toString(); } }
    public static final class LazyCtor { static { INIT_LOG.append("LazyCtor;"); } public final String seen = INIT_LOG.toString(); }
    public static final class LazyField { static { INIT_LOG.append("LazyField;"); } public static int value = 5; }
    public static final class ParamType { static { INIT_LOG.append("ParamType;"); } }
    public static final class ReturnType { static { INIT_LOG.append("ReturnType;"); } }
    public static ReturnType takes(ParamType p) { return null; }
    public static float half(float f) { return f / 2; }
    public static double twice(double d) { return d * 2; }
    public static short shortOf(short s) { return s; }
    public static int codeOf(char c) { return c; }
    public static int sizeOf(Collection<?> c) { return c.size(); }
    public static byte byteOf(byte b) { return b; }

    public static final class Throws {
        public Throws(boolean fail) { if (fail) throw new UnsupportedOperationException("ctor failed"); }
    }

    public static String run() {
        StringBuilder out = new StringBuilder();
        try {
            cases(out);
        } catch (Throwable t) {
            out.append("unexpected=").append(t).append('\n');
        }
        return out.toString();
    }

    private static void line(StringBuilder out, String name, Object value) {
        out.append(name).append('=').append(value).append('\n');
    }

    /** Runs `action`, printing its result or the exception it throws (and the cause's type). */
    private static void attempt(StringBuilder out, String name, ThrowingSupplier action) {
        try {
            line(out, name, action.get());
        } catch (InvocationTargetException e) {
            line(out, name, "InvocationTargetException(" + e.getCause() + ")");
        } catch (Throwable t) {
            line(out, name, t.getClass().getName() + (t.getMessage() == null ? "" : ": " + t.getMessage()));
        }
    }

    interface ThrowingSupplier { Object get() throws Throwable; }

    private static void cases(StringBuilder out) throws Throwable {
        Class<Base> b = Base.class;
        Derived d = new Derived();
        Base base = new Base();

        // Static methods: exact, widened and unboxed arguments; varargs as an array.
        Method add = b.getMethod("add", int.class, int.class);
        attempt(out, "static_add", () -> add.invoke(null, 2, 3));
        attempt(out, "static_add_short_widened", () -> add.invoke(null, (short) 2, (byte) 3));
        attempt(out, "static_add_char_widened", () -> add.invoke(null, 'a', 1));
        attempt(out, "static_add_long_narrowing", () -> add.invoke(null, 2L, 3));
        attempt(out, "static_add_null_primitive", () -> add.invoke(null, null, 3));
        attempt(out, "static_add_wrong_count", () -> add.invoke(null, 1));
        attempt(out, "static_add_string", () -> add.invoke(null, "2", 3));
        attempt(out, "static_receiver_ignored", () -> add.invoke("ignored", 4, 5));
        Method widen = b.getMethod("widen", long.class, double.class);
        attempt(out, "widen_int_float", () -> widen.invoke(null, 7, 2.5f));
        Method join = b.getMethod("join", String[].class);
        attempt(out, "varargs_array", () -> join.invoke(null, (Object) new String[]{"a", "b", "c"}));
        Method echo = b.getMethod("echo", Object.class);
        attempt(out, "echo_null", () -> echo.invoke(null, (Object) null));
        attempt(out, "echo_boxed", () -> echo.invoke(null, 42));
        Method next = b.getMethod("next", char.class);
        attempt(out, "char_result", () -> next.invoke(null, 'y'));
        Method not = b.getMethod("not", boolean.class);
        attempt(out, "boolean_result", () -> not.invoke(null, true));
        attempt(out, "boolean_from_int", () -> not.invoke(null, 1));
        Method array = b.getMethod("array", int.class);
        attempt(out, "array_result", () -> ((int[]) array.invoke(null, 4)).length);
        Method fail = b.getMethod("fail", String.class);
        attempt(out, "target_throws", () -> fail.invoke(null, "boom"));

        // Instance methods: virtual dispatch, interface and default methods, receivers.
        Method name = b.getMethod("name");
        attempt(out, "virtual_on_base", () -> name.invoke(base));
        attempt(out, "virtual_on_derived", () -> name.invoke(d));
        Method hello = b.getMethod("hello", String.class);
        attempt(out, "virtual_with_arg", () -> hello.invoke(d, "copper"));
        attempt(out, "null_receiver", () -> hello.invoke(null, "x"));
        attempt(out, "wrong_receiver", () -> hello.invoke("not a base", "x"));
        Method shapeName = Shape.class.getMethod("name");
        attempt(out, "interface_method", () -> shapeName.invoke(d));
        Method describe = Shape.class.getMethod("describe");
        attempt(out, "default_method", () -> describe.invoke(base));
        Method hidden = b.getDeclaredMethod("hidden", int.class);
        attempt(out, "private_without_access", () -> hidden.invoke(base, 1));
        hidden.setAccessible(true);
        attempt(out, "private_with_access", () -> hidden.invoke(d, 2));
        Method toStr = Object.class.getMethod("toString");
        attempt(out, "object_method_on_string", () -> toStr.invoke("text"));
        Method listSize = List.class.getMethod("size");
        attempt(out, "jdk_interface", () -> listSize.invoke(List.of(1, 2, 3)));

        // More conversions: long to float, byte to double, byte to short, no int to char or short,
        // interface and array parameters.
        Method half = Test.class.getMethod("half", float.class);
        attempt(out, "long_to_float", () -> half.invoke(null, 16_777_217L));
        attempt(out, "double_to_float", () -> half.invoke(null, 1.0));
        Method twice = Test.class.getMethod("twice", double.class);
        attempt(out, "byte_to_double", () -> twice.invoke(null, (byte) -4));
        attempt(out, "char_to_double", () -> twice.invoke(null, 'A'));
        attempt(out, "float_to_double", () -> twice.invoke(null, 0.25f));
        attempt(out, "boolean_to_double", () -> twice.invoke(null, true));
        Method shortOf = Test.class.getMethod("shortOf", short.class);
        attempt(out, "byte_to_short", () -> shortOf.invoke(null, (byte) -7));
        attempt(out, "int_to_short", () -> shortOf.invoke(null, 7));
        attempt(out, "char_to_short", () -> shortOf.invoke(null, 'a'));
        Method codeOf = Test.class.getMethod("codeOf", char.class);
        attempt(out, "int_to_char", () -> codeOf.invoke(null, 66));
        attempt(out, "byte_to_char", () -> codeOf.invoke(null, (byte) 66));
        attempt(out, "char_to_char", () -> codeOf.invoke(null, 'B'));
        Method byteOf = Test.class.getMethod("byteOf", byte.class);
        attempt(out, "byte_result", () -> byteOf.invoke(null, (byte) -128));
        attempt(out, "number_subclass", () -> byteOf.invoke(null, new java.util.concurrent.atomic.AtomicInteger(1)));
        Method sizeOf = Test.class.getMethod("sizeOf", Collection.class);
        attempt(out, "interface_parameter", () -> sizeOf.invoke(null, new ArrayList<>(List.of(1, 2))));
        attempt(out, "interface_parameter_mismatch", () -> sizeOf.invoke(null, "not a collection"));
        attempt(out, "array_parameter_mismatch", () -> join.invoke(null, (Object) new Object[]{"a"}));
        attempt(out, "primitive_array_mismatch", () -> join.invoke(null, (Object) new int[]{1}));
        attempt(out, "array_parameter_null", () -> join.invoke(null, (Object) null));
        attempt(out, "null_args_array", () -> name.invoke(d, (Object[]) null));
        attempt(out, "null_args_array_wrong_count", () -> add.invoke(null, (Object[]) null));

        // Receivers the accessor itself checks (setAccessible skips Method.invoke's own check).
        Method helloOpen = b.getMethod("hello", String.class);
        helloOpen.setAccessible(true);
        attempt(out, "null_receiver_accessible", () -> helloOpen.invoke(null, "x"));
        attempt(out, "wrong_receiver_accessible", () -> helloOpen.invoke("not a base", "x"));
        attempt(out, "wrong_count_accessible", () -> helloOpen.invoke(d));

        // Class initialization: the declaring class is initialized, parameter and return types
        // are not.
        attempt(out, "static_init_on_invoke", () -> LazyStatic.class.getMethod("get").invoke(null));
        attempt(out, "init_on_new_instance", () -> LazyCtor.class.getConstructor().newInstance().seen);
        attempt(out, "init_on_static_get", () -> LazyField.class.getField("value").getInt(null) + " " + INIT_LOG);
        attempt(out, "no_init_of_signature_types", () -> {
            Test.class.getMethod("takes", ParamType.class).invoke(null, (Object) null);
            return INIT_LOG.toString();
        });

        // Constructors.
        Constructor<Base> noArgs = b.getConstructor();
        attempt(out, "ctor_no_args", () -> noArgs.newInstance().label);
        Constructor<Base> labelled = b.getConstructor(String.class);
        attempt(out, "ctor_with_arg", () -> labelled.newInstance("made").label);
        attempt(out, "ctor_wrong_type", () -> labelled.newInstance(5));
        attempt(out, "ctor_wrong_count", () -> labelled.newInstance("a", "b"));
        attempt(out, "ctor_null_args", () -> noArgs.newInstance((Object[]) null).label);
        attempt(out, "ctor_abstract", () -> Abstract.class.getConstructor().newInstance());
        Constructor<Throws> throwing = Throws.class.getConstructor(boolean.class);
        attempt(out, "ctor_throws", () -> throwing.newInstance(true));
        attempt(out, "ctor_ok", () -> throwing.newInstance(false) != null);

        // Fields: reads with widening, writes with unboxing, statics, finals, privates.
        Field count = b.getField("count");
        attempt(out, "field_get", () -> count.get(d));
        attempt(out, "field_getInt", () -> count.getInt(d));
        attempt(out, "field_getLong_widened", () -> count.getLong(d));
        attempt(out, "field_getDouble_widened", () -> count.getDouble(d));
        attempt(out, "field_getShort_narrowing", () -> count.getShort(d));
        attempt(out, "field_getBoolean_wrong", () -> count.getBoolean(d));
        attempt(out, "field_set_int", () -> { count.setInt(d, 9); return d.count; });
        attempt(out, "field_set_boxed", () -> { count.set(d, 11); return d.count; });
        attempt(out, "field_set_byte_widened", () -> { count.setByte(d, (byte) 4); return d.count; });
        attempt(out, "field_set_long_narrowing", () -> { count.setLong(d, 4L); return d.count; });
        attempt(out, "field_set_string", () -> { count.set(d, "x"); return d.count; });
        attempt(out, "field_null_receiver", () -> count.get(null));
        attempt(out, "field_wrong_receiver", () -> count.get("not a base"));
        Field total = b.getField("total");
        attempt(out, "static_get", () -> total.get(null));
        attempt(out, "static_set", () -> { total.setLong(null, 99L); return Base.total; });
        attempt(out, "static_get_float_widened", () -> total.getFloat(null));
        Field label = b.getField("label");
        attempt(out, "final_set_without_access", () -> { label.set(d, "changed"); return d.label; });
        label.setAccessible(true);
        attempt(out, "final_set_with_access", () -> { label.set(d, "changed"); return d.label; });
        Field secret = b.getDeclaredField("secret");
        attempt(out, "private_get_without_access", () -> secret.get(base));
        secret.setAccessible(true);
        attempt(out, "private_get_with_access", () -> secret.getDouble(base));
        Class<Derived> dc = Derived.class;
        attempt(out, "byte_field", () -> dc.getField("small").get(d) + "," + dc.getField("small").getInt(d));
        attempt(out, "char_field", () -> dc.getField("letter").get(d) + "," + dc.getField("letter").getInt(d));
        attempt(out, "short_field", () -> dc.getField("mid").getLong(d));
        attempt(out, "float_field", () -> dc.getField("ratio").getDouble(d));
        attempt(out, "boolean_field", () -> dc.getField("flag").getBoolean(d));
        attempt(out, "boolean_field_as_int", () -> dc.getField("flag").getInt(d));
        attempt(out, "object_field", () -> dc.getField("any").get(d));
        attempt(out, "object_field_set", () -> { dc.getField("any").set(d, 5); return d.any; });
        attempt(out, "char_set_from_int", () -> { dc.getField("letter").setInt(d, 66); return d.letter; });
        attempt(out, "inherited_field", () -> dc.getField("count").getInt(d));

        // Many calls, so the workload also measures the steady state.
        long sum = 0;
        for (int i = 0; i < 2000; i++) {
            sum += (Integer) add.invoke(null, i, 1);
            sum += count.getInt(d);
            count.setInt(d, i);
        }
        line(out, "loop_sum", sum);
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
