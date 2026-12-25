package dev.copperbrew.translate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** The classes of some jars, read for their shape only: supertypes, fields and methods. Java's own are read as asked for. */
final class Index {
    /** {@code methods} by name and descriptor, {@code fields} by name; both give the access flags. */
    record Shape(String name, int access, String parent, List<String> interfaces, Map<String, Integer> methods,
            Map<String, Integer> fields, Map<String, String> fieldTypes) {
        boolean isInterface() {
            return (access & Opcodes.ACC_INTERFACE) != 0;
        }
    }

    private final Map<String, Shape> shapes = new TreeMap<>();
    private final Set<String> absent = new HashSet<>();
    private final Map<String, Path> from = new HashMap<>();

    Index(Collection<Path> jars) throws IOException {
        for (Path jar : jars) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                for (var e : java.util.Collections.list(zip.entries())) {
                    if (e.getName().endsWith(".class") && !e.getName().startsWith("META-INF/")) {
                        try (InputStream in = zip.getInputStream(e)) {
                            Shape shape = read(in.readAllBytes());
                            if (shapes.putIfAbsent(shape.name, shape) == null) {
                                from.put(shape.name, jar);
                            }
                        }
                    }
                }
            }
        }
    }

    static Shape read(byte[] bytes) {
        ClassReader reader = new ClassReader(bytes);
        Map<String, Integer> methods = new HashMap<>();
        Map<String, Integer> fields = new HashMap<>();
        Map<String, String> types = new HashMap<>();
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
                methods.put(name + desc, access);
                return null;
            }

            @Override
            public FieldVisitor visitField(int access, String name, String desc, String signature, Object value) {
                fields.put(name, access);
                types.put(name, desc);
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return new Shape(reader.getClassName(), reader.getAccess(), reader.getSuperName(), List.of(reader.getInterfaces()),
                methods, fields, types);
    }

    /** The class file of one of the jars' classes. */
    byte[] bytes(String name) throws IOException {
        try (ZipFile zip = new ZipFile(from.get(name).toFile()); InputStream in = zip.getInputStream(zip.getEntry(name + ".class"))) {
            return in.readAllBytes();
        }
    }

    void add(Shape shape) {
        shapes.put(shape.name, shape);
    }

    Collection<Shape> all() {
        return shapes.values();
    }

    /** Null when no jar, nor Java, has it. */
    Shape get(String name) {
        Shape shape = shapes.get(name);
        if (shape == null && name != null && absent.add(name)) {
            try (InputStream in = ClassLoader.getPlatformClassLoader().getResourceAsStream(name + ".class")) {
                if (in != null) {
                    shape = read(in.readAllBytes());
                    shapes.put(name, shape);
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        return shape;
    }

    /** The class and all it extends and implements, nearest first. */
    Set<String> lineage(String name) {
        Set<String> seen = new LinkedHashSet<>();
        ArrayDeque<String> next = new ArrayDeque<>();
        next.add(name);
        while (!next.isEmpty()) {
            String at = next.poll();
            if (!seen.add(at)) {
                continue;
            }
            Shape shape = get(at);
            if (shape != null) {
                if (shape.parent != null) {
                    next.add(shape.parent);
                }
                next.addAll(shape.interfaces);
            }
        }
        if (get(name) != null) {
            seen.add("java/lang/Object"); // an interface's callers may call Object's methods
        }
        return seen;
    }

    /** The class whose method (name and descriptor) a call on {@code owner} runs, or null. */
    String methodOwner(String owner, String nameAndDesc) {
        for (String c : lineage(owner)) {
            Shape shape = get(c);
            if (shape != null && shape.methods.containsKey(nameAndDesc)) {
                return c;
            }
        }
        return null;
    }

    String fieldOwner(String owner, String name) {
        for (String c : lineage(owner)) {
            Shape shape = get(c);
            if (shape != null && shape.fields.containsKey(name)) {
                return c;
            }
        }
        return null;
    }

    boolean isA(String name, String parent) {
        return lineage(name).contains(parent);
    }
}
