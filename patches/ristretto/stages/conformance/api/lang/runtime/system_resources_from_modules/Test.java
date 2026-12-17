import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.Collections;

/**
 * ClassLoader.getResource, getResourceAsStream and getResources find the class files of the JDK's
 * own modules through the built-in loaders, the first time they are asked (bytecode libraries
 * such as ASM, javassist and Mixin read JDK classes this way), and keep resources in packages that
 * are not open encapsulated.
 */
public class Test {
    static String describe(InputStream in) throws IOException {
        if (in == null) {
            return "null";
        }
        try (in) {
            byte[] bytes = in.readAllBytes();
            boolean magic = bytes.length > 4 && (bytes[0] & 0xff) == 0xca && (bytes[1] & 0xff) == 0xfe
                && (bytes[2] & 0xff) == 0xba && (bytes[3] & 0xff) == 0xbe;
            return "class file, magic " + magic;
        }
    }

    static void line(String label, Object value) {
        System.out.println(label + "=" + value);
    }

    public static void main(String[] args) throws Exception {
        ClassLoader app = ClassLoader.getSystemClassLoader();
        // Asked by name first, before anything else reads these modules' resources.
        line("system_url", ClassLoader.getSystemResource("java/lang/Object.class"));
        line("system_stream", describe(ClassLoader.getSystemResourceAsStream("java/util/HashMap.class")));
        line("context_stream", describe(Thread.currentThread().getContextClassLoader()
            .getResourceAsStream("java/util/concurrent/ConcurrentHashMap.class")));
        line("other_module", app.getResource("java/util/logging/Logger.class"));
        line("platform_loader", ClassLoader.getPlatformClassLoader().getResource("java/sql/Connection.class"));
        line("resources_count", Collections.list(app.getResources("java/lang/String.class")).size());
        URL url = app.getResource("java/lang/Runnable.class");
        line("url_stream", describe(url == null ? null : url.openStream()));
        line("missing_class", app.getResource("java/lang/NoSuchClassAnywhere.class"));
        line("encapsulated_resource", app.getResource("java/lang/uniName.dat"));
        line("no_package", app.getResource("NoSuchTopLevelResource.txt"));
        line("own_class", app.getResource("Test.class") != null);
        line("class_relative", describe(Object.class.getResourceAsStream("Object.class")));
    }
}
