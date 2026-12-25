package dev.copperbrew.old;

import net.minecraft.launchwrapper.IClassTransformer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Minecraft's classes with everything in them public and changeable: Copperbrew's game side stands in
 * for much of the game, and is compiled against them opened the same way. A call to a method that was
 * private still names its class, so no mod's method of the same name takes its place.
 */
public final class Opened implements IClassTransformer {
    private static int open(int access) {
        return access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED | Opcodes.ACC_FINAL) | Opcodes.ACC_PUBLIC;
    }

    @Override
    public byte[] transform(String name, String transformed, byte[] code) {
        if (code == null || name.startsWith("dev.copperbrew.")) {
            return code;
        }
        if (draws(code)) {
            code = recorded(code);
        }
        if (!transformed.startsWith("net.minecraft.")) {
            return code;
        }
        ClassReader reader = new ClassReader(code);
        if ((reader.getAccess() & Opcodes.ACC_INTERFACE) != 0) {
            return code;
        }
        ClassWriter writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM5, writer) {
            @Override
            public void visit(int version, int access, String name, String signature, String parent, String[] interfaces) {
                super.visit(version, open(access), name, signature, parent, interfaces);
            }

            @Override
            public void visitInnerClass(String name, String outer, String inner, int access) {
                super.visitInnerClass(name, outer, inner, name.startsWith("net/minecraft/") ? open(access) : access);
            }

            @Override
            public FieldVisitor visitField(int access, String name, String type, String signature, Object value) {
                // An enum's own list stays as its class made it.
                return super.visitField((access & Opcodes.ACC_SYNTHETIC) != 0 ? access : open(access), name, type, signature, value);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String type, String signature, String[] thrown) {
                return super.visitMethod("<clinit>".equals(name) || (access & Opcodes.ACC_SYNTHETIC) != 0 ? access : open(access), name, type, signature, thrown);
            }
        }, 0);
        return writer.toByteArray();
    }

    private static final java.util.Set<String> DRAWING = new java.util.HashSet<>(java.util.Arrays.asList("glEnable", "glDisable", "glBindTexture", "glScissor", "glActiveTexture"));
    private static final byte[] LIBRARY = "org/lwjgl/opengl/GL1".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    /** Whether the class names OpenGL's own. */
    private static boolean draws(byte[] code) {
        next:
        for (int i = 0; i < code.length - LIBRARY.length; i++) {
            for (int k = 0; k < LIBRARY.length; k++) {
                if (code[i + k] != LIBRARY[k]) {
                    continue next;
                }
            }
            return true;
        }
        return false;
    }

    private static byte[] recorded(byte[] code) {
        ClassReader reader = new ClassReader(code);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM5, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String type, String signature, String[] thrown) {
                return new MethodVisitor(Opcodes.ASM5, super.visitMethod(access, name, type, signature, thrown)) {
                    @Override
                    public void visitMethodInsn(int kind, String owner, String name, String type, boolean ofInterface) {
                        boolean ours = owner.startsWith("org/lwjgl/opengl/GL1") && DRAWING.contains(name);
                        super.visitMethodInsn(kind, ours ? "dev/copperbrew/old/game/Gl" : owner, name, type, ofInterface);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }
}
