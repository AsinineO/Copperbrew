import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Collections;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Minecraft's classes as Forge changes them while the game starts, written to a jar to compile against:
 *  {@code Patch <package of FML> <client.jar> <out.jar>}, with Forge and its libraries on the class path. */
public final class Patch {
    public static void main(String[] args) throws Exception {
        Class<?> manager = Class.forName(args[0] + ".common.patcher.ClassPatchManager");
        Class<?> side = Class.forName(args[0] + ".relauncher.Side");
        try {
            java.lang.reflect.Field of = Class.forName(args[0] + ".relauncher.FMLRelaunchLog").getDeclaredField("side"); // its log asks, in 1.7.10
            of.setAccessible(true);
            of.set(null, side.getField("CLIENT").get(null));
        } catch (ReflectiveOperationException none) {
            // a newer one needs no telling
        }
        Object patches = manager.getField("INSTANCE").get(null);
        manager.getMethod("setup", side).invoke(patches, side.getField("CLIENT").get(null));
        Method apply = manager.getMethod("applyPatch", String.class, String.class, byte[].class);
        int changed = 0;
        try (ZipFile client = new ZipFile(args[1]); ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(new File(args[2]).toPath()))) {
            for (ZipEntry entry : Collections.list(client.entries())) {
                if (!entry.getName().endsWith(".class")) {
                    continue;
                }
                ByteArrayOutputStream read = new ByteArrayOutputStream();
                try (InputStream in = client.getInputStream(entry)) {
                    byte[] some = new byte[8192];
                    for (int n; (n = in.read(some)) > 0; ) {
                        read.write(some, 0, n);
                    }
                }
                String name = entry.getName().substring(0, entry.getName().length() - 6).replace('/', '.');
                byte[] made = (byte[]) apply.invoke(patches, name, name, read.toByteArray());
                changed += java.util.Arrays.equals(made, read.toByteArray()) ? 0 : 1;
                out.putNextEntry(new ZipEntry(entry.getName()));
                out.write(made);
            }
        }
        System.out.println(changed + " classes changed by Forge");
    }
}
