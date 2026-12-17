package dev.copperbrew.fabric;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Mods' access wideners ({@code accessWidener v1/v2} and {@code classTweaker v1} files): they make
 * Minecraft's classes, methods and fields public ("accessible"), open to subclasses
 * ("extendable") or writable ("mutable"). Fabric Loader applies every mod's file to the game's
 * classes as they load, before Mixin; so does the game class loader here. {@code transitive-} only
 * matters when compiling mods. {@code inject-interface} lines are for compiling too: at runtime the
 * mods' mixins add those interfaces. Names are used as written: Minecraft 26.x is unobfuscated.
 * Written for Copperbrew from the file format.
 */
final class AccessWidener {
    private static final int ACCESSIBLE = 1;
    private static final int EXTENDABLE = 2;
    private static final int MUTABLE = 4;

    /** Changes for one class: to the class itself, and to members by name + descriptor. */
    private static final class Rules {
        int self;
        final Map<String, Integer> methods = new HashMap<>();
        final Map<String, Integer> fields = new HashMap<>();
    }

    private final Map<String, Rules> classes = new HashMap<>();
    /** Classes whose InnerClasses table lists a class with rules. */
    private final Set<String> outers = new HashSet<>();
    private int entries;

    /** Adds one file's rules; returns the number of entries read. */
    int add(String text, String source) {
        String[] lines = text.split("\r?\n");
        int first = -1;
        for (int i = 0; i < lines.length; i++) {
            if (!strip(lines[i]).isEmpty()) {
                first = i;
                break;
            }
        }
        if (first < 0) {
            return 0;
        }
        String[] header = strip(lines[first]).split("\\s+");
        if (header.length < 2 || !(header[0].equals("accessWidener") || header[0].equals("classTweaker"))) {
            throw new IllegalArgumentException(source + ": not an access widener (" + lines[first] + ")");
        }
        int read = 0;
        for (int i = first + 1; i < lines.length; i++) {
            String line = strip(lines[i]);
            if (line.isEmpty()) {
                continue;
            }
            String[] t = line.split("\\s+");
            String kind = t[0].startsWith("transitive-") ? t[0].substring("transitive-".length()) : t[0];
            int flag = switch (kind) {
                case "accessible" -> ACCESSIBLE;
                case "extendable" -> EXTENDABLE;
                case "mutable" -> MUTABLE;
                default -> 0; // inject-interface and anything newer: not applied at runtime
            };
            if (flag == 0 || t.length < 3) {
                continue;
            }
            Rules rules = classes.computeIfAbsent(t[2], k -> new Rules());
            for (int dollar = t[2].indexOf('$'); dollar > 0; dollar = t[2].indexOf('$', dollar + 1)) {
                outers.add(t[2].substring(0, dollar));
            }
            switch (t[1]) {
                case "class" -> rules.self |= flag;
                case "method" -> {
                    rules.methods.merge(t[3] + t[4], flag, (a, b) -> a | b);
                    // A member made accessible or extendable needs its class to be so too.
                    rules.self |= flag == EXTENDABLE ? EXTENDABLE : ACCESSIBLE;
                }
                case "field" -> {
                    rules.fields.merge(t[3] + t[4], flag, (a, b) -> a | b);
                    if (flag == ACCESSIBLE) {
                        rules.self |= ACCESSIBLE;
                    }
                }
                default -> throw new IllegalArgumentException(source + ": unknown target " + t[1]);
            }
            read++;
        }
        entries += read;
        return read;
    }

    private static String strip(String line) {
        int hash = line.indexOf('#');
        return (hash >= 0 ? line.substring(0, hash) : line).strip();
    }

    int size() {
        return entries;
    }

    Set<String> targets() {
        return classes.keySet();
    }

    /** The class with its access widened, or the same bytes if no rule names it. */
    byte[] apply(String internalName, byte[] bytes) {
        Rules found = classes.get(internalName);
        if (found == null && !outers.contains(internalName)) {
            return bytes;
        }
        // An outer class is rewritten for its InnerClasses table, which records nested classes' access.
        Rules rules = found == null ? new Rules() : found;
        ClassReader reader = new ClassReader(bytes);
        ClassWriter writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visit(int version, int access, String name, String signature, String superName,
                    String[] interfaces) {
                super.visit(version, classAccess(access, rules.self), name, signature, superName, interfaces);
            }

            @Override
            public void visitInnerClass(String name, String outerName, String innerName, int access) {
                Rules inner = classes.get(name);
                super.visitInnerClass(name, outerName, innerName,
                        inner == null ? access : classAccess(access, inner.self));
            }

            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature,
                    Object value) {
                Integer flags = rules.fields.get(name + descriptor);
                if (flags != null) {
                    if ((flags & ACCESSIBLE) != 0) {
                        access = makePublic(access);
                    }
                    if ((flags & MUTABLE) != 0) {
                        access &= ~Opcodes.ACC_FINAL;
                    }
                }
                return super.visitField(access, name, descriptor, signature, value);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                Integer flags = rules.methods.get(name + descriptor);
                if (flags != null) {
                    boolean wasPrivate = (access & Opcodes.ACC_PRIVATE) != 0;
                    boolean special = (access & Opcodes.ACC_STATIC) != 0 || name.equals("<init>");
                    if ((flags & ACCESSIBLE) != 0) {
                        access = makePublic(access);
                        // A private method made public must not start being overridden.
                        if (wasPrivate && !special && (flags & EXTENDABLE) == 0) {
                            access |= Opcodes.ACC_FINAL;
                        }
                    }
                    if ((flags & EXTENDABLE) != 0) {
                        if ((access & Opcodes.ACC_PRIVATE) != 0) {
                            access = (access & ~Opcodes.ACC_PRIVATE) | Opcodes.ACC_PROTECTED;
                        }
                        access &= ~Opcodes.ACC_FINAL;
                    }
                }
                return super.visitMethod(access, name, descriptor, signature, exceptions);
            }
        }, 0);
        return writer.toByteArray();
    }

    private static int classAccess(int access, int flags) {
        if ((flags & (ACCESSIBLE | EXTENDABLE)) != 0) {
            access = makePublic(access);
        }
        if ((flags & EXTENDABLE) != 0) {
            access &= ~Opcodes.ACC_FINAL;
        }
        return access;
    }

    private static int makePublic(int access) {
        return (access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PUBLIC;
    }
}
