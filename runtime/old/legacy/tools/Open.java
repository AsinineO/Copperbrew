import dev.copperbrew.old.Opened;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/** The jar's Minecraft classes as {@link Opened} has them when the game runs: {@code Open <in.jar> <out.jar>}. */
public final class Open {
    public static void main(String[] args) throws Exception {
        try (ZipFile in = new ZipFile(args[0]); ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(new File(args[1]).toPath()))) {
            for (ZipEntry entry : Collections.list(in.entries())) {
                if (!entry.getName().endsWith(".class")) {
                    continue;
                }
                ByteArrayOutputStream read = new ByteArrayOutputStream();
                try (InputStream from = in.getInputStream(entry)) {
                    byte[] some = new byte[8192];
                    for (int n; (n = from.read(some)) > 0; ) {
                        read.write(some, 0, n);
                    }
                }
                String name = entry.getName().substring(0, entry.getName().length() - 6).replace('/', '.');
                out.putNextEntry(new ZipEntry(entry.getName()));
                out.write(nested(new Opened().transform(name, name, read.toByteArray()), in));
            }
        }
    }

    /** 1.7.10 lost which classes are inside which: the compiler is told by their names. */
    private static byte[] nested(byte[] code, ZipFile all) {
        ClassReader reader = new ClassReader(code);
        String own = reader.getClassName();
        Set<String> missing = new TreeSet<>();
        for (ZipEntry entry : Collections.list(all.entries())) {
            String name = entry.getName().replace(".class", "");
            int cut = name.lastIndexOf('$');
            if (cut > 0 && !Character.isDigit(name.charAt(cut + 1)) && (name.equals(own) || name.substring(0, cut).equals(own))) {
                missing.add(name);
            }
        }
        if (missing.isEmpty()) {
            return code;
        }
        ClassWriter writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM5, writer) {
            @Override
            public void visitInnerClass(String name, String outer, String inner, int access) {
                missing.remove(name);
                super.visitInnerClass(name, outer, inner, access);
            }

            @Override
            public void visitEnd() {
                for (String name : missing) {
                    int cut = name.lastIndexOf('$');
                    super.visitInnerClass(name, name.substring(0, cut), name.substring(cut + 1), Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC);
                }
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }
}
