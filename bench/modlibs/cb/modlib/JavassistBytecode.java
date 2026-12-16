package cb.modlib;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.*;
import java.util.function.IntUnaryOperator;
import javassist.*;
import javassist.bytecode.AnnotationsAttribute;
import javassist.bytecode.ClassFile;

/**
 * Bytecode work with javassist, which YUNG's API bundles (through Reflections, to find annotated
 * classes at start-up): reading class files from the class path (the JDK's own included), scanning
 * annotations the way Reflections does, compiling new methods from source with javassist's own
 * compiler, editing an existing class, and defining the results in class loaders. Runs the
 * javassist bundled in YUNG's API (extracted into ../cache by scripts/build_bench.py; never
 * copied into this repository).
 */
public final class JavassistBytecode {
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Registered { String value(); }

    @Registered("copper")
    public static final class Target {
        public static int calls;
        public int square(int x) { return x * x; }
    }

    /** A class loader that defines what it is given, and asks its parent for everything else. */
    static final class Definer extends ClassLoader {
        Definer() { super(JavassistBytecode.class.getClassLoader()); }
        Class<?> define(String name, byte[] bytes) { return defineClass(name, bytes, 0, bytes.length); }
    }

    public static String run() throws Exception {
        StringBuilder out = new StringBuilder();
        // Reading the JDK's own classes through the system class path only, as most javassist
        // users do: javassist asks the context class loader for each class file.
        ClassPool system = new ClassPool(true);
        for (String name : new String[]{"java.lang.Object", "java.util.ArrayList", "java.util.HashMap", "java.lang.String"}) {
            CtClass c = system.get(name);
            CtClass superclass = c.getSuperclass();
            out.append("read=").append(name).append(" super=").append(superclass == null ? "none" : superclass.getName())
                .append(" interfaces=").append(c.getInterfaces().length).append(" methods>0=")
                .append(c.getDeclaredMethods().length > 0).append('\n');
        }

        ClassPool pool = new ClassPool(true);
        pool.insertClassPath(new ClassClassPath(JavassistBytecode.class));

        // Annotations, read from the class file the way Reflections scans a jar.
        InputStream in = JavassistBytecode.class.getClassLoader().getResourceAsStream("cb/modlib/JavassistBytecode$Target.class");
        ClassFile cf = new ClassFile(new DataInputStream(in));
        AnnotationsAttribute visible = (AnnotationsAttribute) cf.getAttribute(AnnotationsAttribute.visibleTag);
        out.append("annotations=").append(visible == null ? "none" : Arrays.toString(visible.getAnnotations())).append('\n');
        out.append("class_file=").append(cf.getName()).append(" methods=").append(cf.getMethods().size())
            .append(" major=").append(cf.getMajorVersion()).append('\n');

        // A new class compiled from source by javassist's compiler.
        CtClass made = pool.makeClass("cb.modlib.gen.SumOfSquares");
        made.addInterface(pool.get("java.util.function.IntUnaryOperator"));
        made.addField(CtField.make("private int offset = 3;", made));
        made.addMethod(CtNewMethod.make(
            "public int applyAsInt(int n) { int s = offset; for (int i = 0; i < n; i++) { s += i * i; } return s; }", made));
        made.addMethod(CtNewMethod.make(
            "public String toString() { return \"SumOfSquares+\" + offset; }", made));
        byte[] bytes = made.toBytecode();
        Class<?> k = new Definer().define("cb.modlib.gen.SumOfSquares", bytes);
        IntUnaryOperator op = (IntUnaryOperator) k.getDeclaredConstructor().newInstance();
        out.append("generated=").append(op.applyAsInt(10)).append(' ').append(op).append(' ')
            .append(bytes.length > 100).append('\n');

        // An existing class, edited: count the calls, then double the result.
        CtClass target = pool.get("cb.modlib.JavassistBytecode$Target");
        target.setName("cb.modlib.gen.EditedTarget");
        CtMethod square = target.getDeclaredMethod("square");
        square.insertBefore("{ calls++; }");
        square.insertAfter("{ $_ = $_ * 2; }");
        Class<?> edited = new Definer().define("cb.modlib.gen.EditedTarget", target.toBytecode());
        Object instance = edited.getDeclaredConstructor().newInstance();
        Object result = edited.getMethod("square", int.class).invoke(instance, 7);
        out.append("edited=").append(result).append(" calls=").append(edited.getField("calls").get(null))
            .append(" annotation_kept=").append(edited.getAnnotation(Registered.class) != null).append('\n');

        // Many small classes, so the workload also measures the compiler's steady state.
        long total = 0;
        for (int i = 0; i < 40; i++) {
            CtClass c = pool.makeClass("cb.modlib.gen.Step" + i);
            c.addInterface(pool.get("java.util.function.IntUnaryOperator"));
            c.addMethod(CtNewMethod.make("public int applyAsInt(int x) { return x * " + i + " + " + (i % 7) + "; }", c));
            IntUnaryOperator f = (IntUnaryOperator) new Definer().define(c.getName(), c.toBytecode())
                .getDeclaredConstructor().newInstance();
            total += f.applyAsInt(i);
            c.detach();
        }
        out.append("loop_total=").append(total).append('\n');
        return out.toString();
    }
}
