import dev.copperbrew.old.Opened;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Collections;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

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
                out.write(new Opened().transform(name, name, read.toByteArray()));
            }
        }
    }
}
