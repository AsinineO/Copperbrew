package cb.bench;

/** Many short-lived objects: without a garbage collector, memory only grows. */
public final class Alloc {
    static final class Node {
        final int value;
        final Node next;
        Node(int value, Node next) { this.value = value; this.next = next; }
    }

    public static String run() {
        long total = 0;
        for (int round = 0; round < 3000; round++) {
            Node head = null;
            for (int i = 0; i < 1000; i++) head = new Node(i ^ round, head);
            for (Node n = head; n != null; n = n.next) total += n.value;
        }
        return "objects=3000000\ntotal=" + total + "\n";
    }
}
