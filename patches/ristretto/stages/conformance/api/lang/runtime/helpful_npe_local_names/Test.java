/**
 * Helpful NullPointerException messages (JEP 358) name local variables and parameters from the
 * LocalVariableTable when the class is compiled with -g, as HotSpot does, and fall back to
 * <localN> / <parameterN> only without it.
 */
public class Test {
    static String staticText;
    String text;
    int[] numbers;

    static int length(String value) {
        return value.length();
    }

    int first(int[] values) {
        return values[0];
    }

    static void attempt(String label, Runnable action) {
        try {
            action.run();
            System.out.println(label + "=no exception");
        } catch (NullPointerException e) {
            System.out.println(label + "=" + e.getMessage());
        }
    }

    public static void main(String[] args) {
        attempt("parameter", () -> length(null));
        attempt("array_parameter", () -> new Test().first(null));
        attempt("local", () -> {
            String local = null;
            local.isEmpty();
        });
        attempt("local_array_store", () -> {
            int[] counts = null;
            counts[1] = 2;
        });
        attempt("local_field_store", () -> {
            Test holder = null;
            holder.text = "x";
        });
        attempt("field_of_local", () -> {
            Test holder = new Test();
            holder.text.length();
        });
        attempt("array_field_of_local", () -> {
            Test holder = new Test();
            holder.numbers[0]++;
        });
        attempt("static_field", () -> staticText.trim());
        attempt("loop_variable", () -> {
            for (String item : new String[] {"a", null}) {
                item.length();
            }
        });
        attempt("reused_slot", () -> {
            {
                String first = "set";
                first.length();
            }
            {
                String second = null;
                second.length();
            }
        });
        attempt("jdk_parameter", () -> new StringBuilder().append((char[]) null));
    }
}
