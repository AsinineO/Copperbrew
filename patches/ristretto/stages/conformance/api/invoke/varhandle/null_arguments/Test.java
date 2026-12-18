import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.invoke.WrongMethodTypeException;

/**
 * VarHandle calls that pass a {@code null} literal, which javac types as {@code Void} in the call
 * site's descriptor, as the JDK's concurrent collections do: the result must be the same as with
 * the declared types, and the cases that must fail still fail the same way.
 */
public class Test {
    static final class Node {
        volatile Node next;
        volatile Object item;
        volatile int count;
        Node(Object item) { this.item = item; }
        public String toString() { return "Node(" + item + ")"; }
    }

    static volatile Object shared;

    static final VarHandle NEXT;
    static final VarHandle ITEM;
    static final VarHandle COUNT;
    static final VarHandle SHARED;
    static final VarHandle NODES = MethodHandles.arrayElementVarHandle(Node[].class);

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            NEXT = lookup.findVarHandle(Node.class, "next", Node.class);
            ITEM = lookup.findVarHandle(Node.class, "item", Object.class);
            COUNT = lookup.findVarHandle(Node.class, "count", int.class);
            SHARED = lookup.findStaticVarHandle(Test.class, "shared", Object.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static String attempt(String label, Runnable action) {
        try {
            action.run();
            return label + ": ok";
        } catch (RuntimeException e) {
            return label + ": " + e.getClass().getSimpleName();
        }
    }

    public static void main(String[] args) {
        Node a = new Node("a");
        Node b = new Node("b");

        // Instance field, every update shape with a null argument.
        System.out.println("cas null->b " + NEXT.compareAndSet(a, null, b) + " " + a.next);
        System.out.println("cas null->b again " + NEXT.compareAndSet(a, null, b) + " " + a.next);
        System.out.println("cas b->null " + NEXT.compareAndSet(a, b, null) + " " + a.next);
        System.out.println("weak cas null->b " + weakUntilSet(a, b) + " " + a.next);
        System.out.println("cae b->null " + (Node) NEXT.compareAndExchange(a, b, null) + " " + a.next);
        System.out.println("cae miss " + (Node) NEXT.compareAndExchange(a, b, null) + " " + a.next);
        NEXT.setVolatile(a, b);
        System.out.println("getAndSet null " + (Node) NEXT.getAndSet(a, null) + " " + a.next);
        NEXT.set(a, b);
        NEXT.setRelease(a, null);
        System.out.println("setRelease null " + a.next);
        System.out.println("item cas a->null " + ITEM.compareAndSet(a, "a", null) + " " + a.item);
        System.out.println("item cas null->x " + ITEM.compareAndSet(a, null, "x") + " " + a.item);
        Object previous = ITEM.getAndSet(a, "y");
        String typed = (String) ITEM.getAndSet(a, "x");
        System.out.println("item getAndSet " + previous + " " + typed + " " + a.item);

        // Static field and array element.
        System.out.println("static cas " + SHARED.compareAndSet(null, "s") + " " + shared);
        System.out.println("static getAndSet " + SHARED.getAndSet(null) + " " + shared);
        Node[] nodes = new Node[2];
        System.out.println("array cas " + NODES.compareAndSet(nodes, 1, null, a) + " " + nodes[1]);
        System.out.println("array cae " + (Node) NODES.compareAndExchange(nodes, 1, a, null) + " " + nodes[1]);

        // Cases that must still fail.
        System.out.println(attempt("null receiver", () -> NEXT.compareAndSet(null, null, b)));
        System.out.println(attempt("null array", () -> NODES.compareAndSet(null, 0, null, a)));
        System.out.println(attempt("array index", () -> NODES.compareAndSet(nodes, 2, null, a)));
        System.out.println(attempt("null into int", () -> COUNT.set(a, null)));
        System.out.println(attempt("wrong type", () -> NEXT.compareAndSet(a, null, (Object) "not a node")));
        System.out.println(attempt("exact with null",
                () -> NEXT.withInvokeExactBehavior().compareAndSet(a, null, b)));
        System.out.println(attempt("exact typed",
                () -> { boolean r = NEXT.withInvokeExactBehavior().compareAndSet(a, (Node) null, b); }));
        System.out.println("final " + a.next + " " + a.item + " " + a.count);
    }

    static boolean weakUntilSet(Node a, Node b) {
        for (int i = 0; i < 1000; i++) {
            if (NEXT.weakCompareAndSet(a, null, b)) {
                return true;
            }
        }
        return false;
    }
}
