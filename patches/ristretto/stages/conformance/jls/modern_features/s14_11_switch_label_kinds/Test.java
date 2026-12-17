import java.util.*;

/**
 * Correctness workload for pattern-matching `switch` (`SwitchBootstraps.typeSwitch` and
 * `enumSwitch`): type patterns, record patterns, guards (which restart the match after the
 * guarded label), `case null`, string, integer and character constants, enum constants (plain and
 * qualified), enums with constant bodies, arrays and interfaces. Compared line by line with the
 * real JVM.
 */
public class Test {
    sealed interface Shape permits Circle, Square, Rect, Tri {}
    record Circle(int r) implements Shape {}
    record Square(int side) implements Shape {}
    record Rect(int w, int h) implements Shape {}
    record Tri(int base, int height) implements Shape {}
    record Pair(Object left, Object right) {}

    enum Color { RED, GREEN, BLUE }

    /** Constants with bodies are instances of anonymous subclasses. */
    enum Op {
        PLUS { int apply(int a, int b) { return a + b; } },
        TIMES { int apply(int a, int b) { return a * b; } },
        NEGATE { int apply(int a, int b) { return -a; } };
        abstract int apply(int a, int b);
    }

    /** An enum with its own field called `name`. */
    enum Named {
        FIRST("one"), SECOND("two");
        final String name;
        Named(String name) { this.name = name; }
    }

    static String shape(Object o) {
        return switch (o) {
            case null -> "null";
            case Circle c when c.r() == 0 -> "dot";
            case Circle c -> "circle " + c.r();
            case Square(int side) when side > 10 -> "big square";
            case Square s -> "square " + s.side();
            case Rect(int w, int h) when w == h -> "square rect " + w;
            case Rect r -> "rect " + r.w() + "x" + r.h();
            case Tri t -> "tri " + t.base() * t.height() / 2;
            case Pair(String a, String b) -> "strings " + a + b;
            case Pair(Integer a, Object b) when a > 5 -> "big int pair " + a + " " + b;
            case Pair(Object a, Object b) -> "pair " + a + " " + b;
            case int[] ints -> "ints " + ints.length;
            case String[] strings -> "strings " + strings.length;
            case Object[] objects -> "objects " + objects.length;
            case CharSequence cs when cs.length() == 0 -> "empty text";
            case String s -> "string " + s;
            case CharSequence cs -> "text " + cs;
            case Integer i when i < 0 -> "negative " + i;
            case Integer i -> "int " + i;
            case Number n -> "number " + n.getClass().getSimpleName() + " " + n;
            case Color c -> "color " + c;
            default -> "other " + o.getClass().getSimpleName();
        };
    }

    static String sealedOnly(Shape s) {
        return switch (s) {
            case Circle c -> "c" + c.r();
            case Square q -> "s" + q.side();
            case Rect r -> "r" + r.w();
            case Tri t -> "t" + t.base();
        };
    }

    static String text(String s) {
        return switch (s) {
            case null -> "null";
            case "copper" -> "metal";
            case "brew" -> "drink";
            case String x when x.startsWith("c") -> "c-word " + x;
            case "" -> "empty";
            case String x -> "word " + x;
        };
    }

    static String number(Integer i) {
        return switch (i) {
            case null -> "null";
            case 0 -> "zero";
            case 1 -> "one";
            case 42 -> "answer";
            case Integer x when x > 1000 -> "large " + x;
            case -1 -> "minus one";
            case Integer x -> "int " + x;
        };
    }

    static String character(Character c) {
        return switch (c) {
            case 'a' -> "a";
            case 'z' -> "z";
            case Character x when Character.isDigit(x) -> "digit " + x;
            case Character x -> "char " + x;
        };
    }

    static String shortNumber(Short s) {
        return switch (s) {
            case 7 -> "seven";
            case Short x when x < 0 -> "negative short " + x;
            case Short x -> "short " + x;
        };
    }

    static String color(Color c) {
        return switch (c) {
            case null -> "null color";
            case RED -> "red";
            case Color x when x.ordinal() > 1 -> "late " + x;
            case GREEN -> "green";
            case Color x -> "other color " + x;
        };
    }

    static String op(Op op) {
        return switch (op) {
            case PLUS -> "plus " + op.apply(2, 3);
            case Op o when o.apply(2, 3) == 6 -> "times";
            case Op o -> "op " + o.name() + " " + o.apply(2, 3);
        };
    }

    static String named(Named n) {
        return switch (n) {
            case FIRST -> "first " + n.name;
            case Named x -> "named " + x.name + " " + x.name();
        };
    }

    /** Qualified enum constants in a type switch (dynamic-constant labels). */
    static String qualified(Object o) {
        return switch (o) {
            case Color.RED -> "qualified red";
            case Op.TIMES -> "qualified times";
            case Color c -> "qualified color " + c;
            case Op x -> "qualified op " + x;
            default -> "qualified other";
        };
    }

    public static String run() {
        StringBuilder out = new StringBuilder();
        Object[] inputs = {
            null, new Circle(0), new Circle(3), new Square(11), new Square(2), new Rect(4, 4),
            new Rect(2, 5), new Tri(4, 6), new Pair("a", "b"), new Pair(9, "x"), new Pair(1, 2),
            new Pair(null, null), new int[3], new String[2], new Integer[]{1, 2}, new Object[0],
            "", "copper", new StringBuilder("sb"), new StringBuilder(), -5, 17, 2.5, 7L,
            (short) 3, (byte) 4, 'q', Color.BLUE, Op.PLUS, Named.SECOND, new Object(), List.of(1),
        };
        for (Object o : inputs) out.append("shape=").append(shape(o)).append('\n');
        for (Shape s : new Shape[]{new Circle(1), new Square(2), new Rect(3, 4), new Tri(5, 6)}) {
            out.append("sealed=").append(sealedOnly(s)).append('\n');
        }
        for (String s : new String[]{null, "copper", "brew", "cup", "", "tea", new String("copper")}) {
            out.append("text=").append(text(s)).append('\n');
        }
        for (Integer i : new Integer[]{null, 0, 1, 42, 5000, -1, 7, Integer.valueOf(1000), 1001}) {
            out.append("number=").append(number(i)).append('\n');
        }
        for (Character c : new Character[]{'a', 'z', '7', 'k'}) {
            out.append("char=").append(character(c)).append('\n');
        }
        for (Short s : new Short[]{7, -2, 300}) out.append("short=").append(shortNumber(s)).append('\n');
        for (Color c : new Color[]{null, Color.RED, Color.GREEN, Color.BLUE}) {
            out.append("color=").append(color(c)).append('\n');
        }
        for (Op o : Op.values()) out.append("op=").append(op(o)).append('\n');
        for (Named n : Named.values()) out.append("named=").append(named(n)).append('\n');
        for (Object o : new Object[]{Color.RED, Color.GREEN, Op.TIMES, Op.PLUS, "x"}) {
            out.append("qualified=").append(qualified(o)).append('\n');
        }
        try {
            out.append("sealed_null=").append(sealedOnly(null)).append('\n');
        } catch (NullPointerException e) {
            out.append("sealed_null=NullPointerException\n");
        }
        try {
            out.append("text_switch_null_ok=").append(text(null)).append('\n');
            out.append("color_null_ok=").append(color(null)).append('\n');
        } catch (Throwable t) {
            out.append("unexpected=").append(t).append('\n');
        }

        // Many executions, so the workload also measures the steady state.
        long sum = 0;
        for (int i = 0; i < 20_000; i++) {
            Object o = inputs[i % inputs.length];
            sum += shape(o).length();
            sum += color(Color.values()[i % 3]).length();
        }
        out.append("loop_sum=").append(sum).append('\n');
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
