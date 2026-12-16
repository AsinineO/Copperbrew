package cb.bench;

import java.lang.invoke.*;
import java.lang.reflect.*;
import java.util.*;

/** ServiceLoader, reflection, method handles and VarHandles: what loaders and libraries use. */
public final class Reflect {
    public int field = 5;
    static int twice(int x) { return x * 2; }

    public static String run() throws Throwable {
        StringBuilder out = new StringBuilder();
        for (Greeter g : ServiceLoader.load(Greeter.class)) out.append("service=").append(g.greet("copper")).append('\n');
        MethodHandle mh = MethodHandles.lookup().findStatic(Reflect.class, "twice", MethodType.methodType(int.class, int.class));
        long s = 0;
        for (int i = 0; i < 100_000; i++) s += (int) mh.invokeExact(i);
        out.append("handles=").append(s).append('\n');
        VarHandle vh = MethodHandles.lookup().findVarHandle(Reflect.class, "field", int.class);
        Reflect r = new Reflect();
        int swaps = 0;
        for (int i = 0; i < 100_000; i++) if (vh.compareAndSet(r, 5 + i, 6 + i)) swaps++;
        out.append("cas=").append(swaps).append('\n');
        Method m = Reflect.class.getDeclaredMethod("twice", int.class);
        out.append("reflect=").append(m.invoke(null, 21)).append('\n');
        Field f = Reflect.class.getField("field");
        out.append("field=").append(f.getInt(r)).append('\n');
        int caught = 0;
        for (int i = 0; i < 20_000; i++) { try { throw new IllegalStateException("x" + i); } catch (IllegalStateException e) { caught++; } }
        out.append("caught=").append(caught).append('\n');
        return out.toString();
    }
}
