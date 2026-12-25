package dev.copperbrew.tweak;

import net.minecraft.launchwrapper.IClassTransformer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** A screen's tooltip goes to Horizon with its lines whole: {@code Pictures.tip} takes them while a screen is recorded. */
public final class Tips implements IClassTransformer {
    @Override
    public byte[] transform(String name, String transformed, byte[] code) {
        if (code == null || !transformed.equals("net.minecraft.client.gui.GuiScreen")) {
            return code;
        }
        ClassReader reader = new ClassReader(code);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM5, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String type, String signature, String[] thrown) {
                MethodVisitor method = super.visitMethod(access, name, type, signature, thrown);
                if (name.equals("drawHoveringText") && type.startsWith("(Ljava/util/List;IIL")) {
                    Label usual = new Label();
                    method.visitVarInsn(Opcodes.ALOAD, 1);
                    method.visitVarInsn(Opcodes.ILOAD, 2);
                    method.visitVarInsn(Opcodes.ILOAD, 3);
                    method.visitMethodInsn(Opcodes.INVOKESTATIC, "dev/copperbrew/old/game/Pictures", "tip", "(Ljava/util/List;II)Z", false);
                    method.visitJumpInsn(Opcodes.IFEQ, usual);
                    method.visitInsn(Opcodes.RETURN);
                    method.visitLabel(usual);
                    method.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                }
                return method;
            }
        }, 0);
        return writer.toByteArray();
    }
}
