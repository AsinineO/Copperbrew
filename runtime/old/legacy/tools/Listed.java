import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** A list of names without the members the jar has not (the server's own), which the renaming tool stops at:
 *  {@code Listed <jar> <list.tsrg> <out.tsrg> <first|last>}, the jar's names being the list's first or last ones. */
public final class Listed {
    public static void main(String[] args) throws Exception {
        Set<String> have = new HashSet<>();
        try (ZipFile jar = new ZipFile(args[0])) {
            for (ZipEntry entry : Collections.list(jar.entries())) {
                if (entry.getName().endsWith(".class")) {
                    try (InputStream in = jar.getInputStream(entry)) {
                        new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM5) {
                            private String of;

                            @Override
                            public void visit(int version, int access, String name, String signature, String parent, String[] interfaces) {
                                of = name;
                                have.add(name);
                            }

                            @Override
                            public FieldVisitor visitField(int access, String name, String type, String signature, Object value) {
                                have.add(of + " " + name);
                                return null;
                            }

                            @Override
                            public MethodVisitor visitMethod(int access, String name, String type, String signature, String[] thrown) {
                                have.add(of + " " + name + "(" + type.chars().filter(c -> c == ';').count());
                                return null;
                            }
                        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                    }
                }
            }
        }
        boolean last = "last".equals(args[3]);
        List<String> out = new ArrayList<>();
        String of = null;
        for (String line : Files.readAllLines(Paths.get(args[1]))) {
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.trim().split(" ");
            String name = parts[last ? parts.length - 1 : 0];
            if (line.charAt(0) != '\t') {
                of = have.contains(name) ? name : null;
                if (of != null) {
                    out.add(line);
                }
            } else if (of != null && have.contains(of + " " + name + (parts.length == 3
                    ? "(" + parts[1].chars().filter(c -> c == ';').count() : ""))) {
                out.add(line);
            }
        }
        Files.write(Paths.get(args[2]), out);
    }
}
