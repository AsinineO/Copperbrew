package dev.copperbrew.fabric;

import dev.copperbrew.fabric.mixin.CopperbrewMixinService;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Arrays;
import java.util.List;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;

/**
 * Loads Minecraft and the mods, applying mods' access wideners and then Mixin's transformer to
 * every class, as Fabric Loader's Knot class loader does. Only the front end, Mixin, MixinExtras and
 * ASM are on the VM's own classpath; everything else is passed in {@code copperbrew.fabric.classpath}
 * (entries separated by the platform's path separator), so every game class comes through here.
 */
final class GameClassLoader extends URLClassLoader {
    static {
        registerAsParallelCapable();
    }

    private volatile IMixinTransformer mixin;
    private volatile AccessWidener widener;
    private volatile ClassCache cache;
    private volatile boolean fromCache;

    /** The classpath in order: a jar's location ({@code file:...}) or a folder. */
    private final List<Object> entries = new ArrayList<>();

    private GameClassLoader(URL[] urls, ClassLoader parent) {
        super("copperbrew-game", urls, parent);
        for (URL url : urls) {
            try {
                File file = new File(url.toURI());
                entries.add(file.isDirectory() ? file : url.toString());
            } catch (URISyntaxException | IllegalArgumentException e) {
                entries.add(url.toString());
            }
        }
    }

    /** The game class loader for {@code copperbrew.fabric.classpath}, or {@code null} if it is not set. */
    static GameClassLoader fromProperty() {
        String path = System.getProperty("copperbrew.fabric.classpath");
        if (path == null || path.isBlank()) {
            return null;
        }
        List<URL> urls = new ArrayList<>();
        for (String entry : path.split(File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            try {
                urls.add(new File(entry).toURI().toURL());
            } catch (MalformedURLException e) {
                throw new IllegalArgumentException("classpath entry " + entry + ": " + e.getMessage(), e);
            }
        }
        File gameSide = gameSideJar();
        if (gameSide != null) {
            try {
                urls.add(gameSide.toURI().toURL());
            } catch (MalformedURLException e) {
                throw new IllegalArgumentException("game-side jar " + gameSide + ": " + e.getMessage(), e);
            }
        }
        return new GameClassLoader(urls.toArray(URL[]::new), GameClassLoader.class.getClassLoader());
    }

    /**
     * Copperbrew's game-side classes ({@code copperbrew-fabric-game.jar} beside the front end's own
     * jar), which call Minecraft directly and so must be defined by this loader; {@code null} when
     * the front end runs from a folder or the jar was not built.
     */
    private static File gameSideJar() {
        try {
            java.security.CodeSource source = GameClassLoader.class.getProtectionDomain().getCodeSource();
            if (source == null) {
                return null;
            }
            File own = new File(source.getLocation().toURI());
            File jar = new File(own.getParentFile(), "copperbrew-fabric-game.jar");
            return own.isFile() && jar.isFile() ? jar : null;
        } catch (URISyntaxException | IllegalArgumentException | SecurityException e) {
            return null;
        }
    }

    /**
     * A jar read as a plain zip file. Reading a class through the class loader's own
     * {@code JarFile} checks the jar's signature for every entry: SHA-512 over each class in
     * Minecraft's signed jar, a tenth of a start in Ristretto, where the JDK's hashing runs as
     * interpreted Java. Game classes are defined unsigned (see {@link #findClass}), so the check
     * buys nothing; the class loader still finds which jar holds a class.
     */
    private static final class Jar {
        final ZipFile zip;
        final CodeSource source;

        /**
         * In a multi-release jar ({@code Multi-Release: true}), each entry's newest copy under
         * {@code META-INF/versions/N/} for an N up to the running Java's, as the JDK's own jar
         * reading picks (log4j finds its caller with its Java 9 copy; the base copy finds none on
         * Java 25). Empty for other jars.
         */
        final Map<String, String> versioned = new java.util.HashMap<>();

        Jar(File file, URL location) throws IOException {
            this.zip = new ZipFile(file);
            this.source = new CodeSource(location, (CodeSigner[]) null);
            ZipEntry manifest = zip.getEntry("META-INF/MANIFEST.MF");
            if (manifest != null) {
                boolean multiRelease;
                try (InputStream in = zip.getInputStream(manifest)) {
                    multiRelease = "true".equalsIgnoreCase(
                            new java.util.jar.Manifest(in).getMainAttributes().getValue("Multi-Release"));
                }
                if (multiRelease) {
                    int java = Runtime.version().feature();
                    Map<String, Integer> best = new java.util.HashMap<>();
                    var all = zip.entries();
                    while (all.hasMoreElements()) {
                        String name = all.nextElement().getName();
                        if (!name.startsWith("META-INF/versions/")) {
                            continue;
                        }
                        int slash = name.indexOf('/', "META-INF/versions/".length());
                        if (slash < 0 || slash == name.length() - 1) {
                            continue;
                        }
                        int version;
                        try {
                            version = Integer.parseInt(name.substring("META-INF/versions/".length(), slash));
                        } catch (NumberFormatException e) {
                            continue;
                        }
                        String plain = name.substring(slash + 1);
                        if (version <= java && version > best.getOrDefault(plain, 0)) {
                            best.put(plain, version);
                            versioned.put(plain, name);
                        }
                    }
                }
            }
        }

        /** The entry for {@code name}, its versioned copy first (see {@link #versioned}). */
        ZipEntry entry(String name) {
            String copy = versioned.get(name);
            if (copy != null) {
                ZipEntry e = zip.getEntry(copy);
                if (e != null) {
                    return e;
                }
            }
            return zip.getEntry(name);
        }

        byte[] read(String entry) throws IOException {
            ZipEntry e = entry(entry);
            if (e == null) {
                throw new IOException(entry + " not found in " + zip.getName());
            }
            try (InputStream in = zip.getInputStream(e)) {
                return in.readAllBytes();
            }
        }
    }

    private final Map<String, Jar> jars = new ConcurrentHashMap<>();

    /** The jar a {@code jar:file:...!/...} URL points into, opened once; null for other URLs. */
    private Jar jarOf(URL url) throws IOException {
        String spec = url.toString();
        int bang = spec.indexOf("!/");
        if (!spec.startsWith("jar:file:") || bang < 0) {
            return null;
        }
        String location = spec.substring("jar:".length(), bang);
        return jarAt(location);
    }

    private Jar jarAt(String location) throws IOException {
        Jar jar = jars.get(location);
        if (jar == null) {
            try {
                URL fileUrl = new URI(location).toURL();
                jar = new Jar(new File(fileUrl.toURI()), fileUrl);
            } catch (URISyntaxException | IllegalArgumentException e) {
                throw new IOException(location + ": " + e.getMessage(), e);
            }
            Jar raced = jars.putIfAbsent(location, jar);
            if (raced != null) {
                jar.zip.close();
                jar = raced;
            }
        }
        return jar;
    }

    /**
     * The URL of {@code name} in each classpath entry that has it, in classpath order, found in
     * the class loader's own plain zip files. URLClassLoader's own lookup opens each jar again as a
     * {@code JarFile}, and the first read from Minecraft's signed jar checks its whole signature
     * list (SHA-512 over a manifest that lists every class: 8% of a start in Ristretto).
     */
    private List<URL> find(String name, boolean all) {
        List<URL> found = new ArrayList<>(1);
        if (name.startsWith("/")) {
            return found;
        }
        for (Object entry : entries) {
            try {
                if (entry instanceof File dir) {
                    File file = new File(dir, name);
                    if (file.exists()) {
                        found.add(file.toURI().toURL());
                    }
                } else {
                    String location = (String) entry;
                    if (jarAt(location).entry(name) != null) {
                        // The location is already encoded (from File.toURI); only the entry name needs it.
                        String entryPath = new URI(null, null, name, null).getRawPath();
                        found.add(new URI("jar:" + location + "!/" + entryPath).toURL());
                    }
                }
            } catch (IOException | URISyntaxException | IllegalArgumentException e) {
                // An entry that cannot be read or named has nothing to give, as in URLClassLoader.
            }
            if (!all && !found.isEmpty()) {
                break;
            }
        }
        return found;
    }

    /** Resources up to this size are handed out as a copy in memory. */
    private static final long SMALL_RESOURCE = 1 << 20;

    /**
     * {@code -Dcopperbrew.fabric.jarReader=plain} also finds and reads resources (not only
     * classes) through the plain zip files, which skips the signature check on the first read
     * from Minecraft's jar (8% of a cached start in Ristretto). Off by default: with it, every
     * first start tried in Ristretto (5 of 5) stopped making progress at a random point, all
     * threads waiting, while with the JDK's lookup none did (3 of 3). The cause is in Ristretto and
     * not yet found; this switch reproduces it.
     */
    private static final boolean JDK_RESOURCES = !"plain".equals(System.getProperty("copperbrew.fabric.jarReader"));

    @Override
    public URL findResource(String name) {
        if (JDK_RESOURCES) {
            return super.findResource(name);
        }
        List<URL> found = find(name, false);
        return found.isEmpty() ? null : found.get(0);
    }

    @Override
    public Enumeration<URL> findResources(String name) throws IOException {
        if (JDK_RESOURCES) {
            return super.findResources(name);
        }
        return Collections.enumeration(find(name, true));
    }

    /** Reads a resource found in a classpath jar straight from the plain zip file. */
    @Override
    public InputStream getResourceAsStream(String name) {
        if (JDK_RESOURCES) {
            return super.getResourceAsStream(name);
        }
        URL url = getResource(name);
        if (url == null) {
            return null;
        }
        try {
            Jar jar = jarOf(url);
            if (jar != null) {
                ZipEntry e = jar.entry(name);
                // Small entries are read whole: an open zip stream holds a native decompressor
                // until it is closed or cleaned up, and callers often never close it. In
                // Ristretto, thousands of those left for the cleaner thread made starts hang.
                if (e != null && e.getSize() >= 0 && e.getSize() <= SMALL_RESOURCE) {
                    return new ByteArrayInputStream(jar.read(name));
                }
                if (e != null) {
                    return jar.zip.getInputStream(e);
                }
            }
            return url.openStream();
        } catch (IOException e) {
            return null;
        }
    }

    void useAccessWidener(AccessWidener accessWidener) {
        this.widener = accessWidener;
    }

    /** A class as Mixin should see it: from its jar, with access widened. */
    byte[] preMixin(String name, byte[] bytes) {
        AccessWidener w = widener;
        return w == null ? bytes : w.apply(name.replace('.', '/'), bytes);
    }

    /**
     * Saves changed classes to {@code classCache}, or, if it is complete, loads classes from it
     * as they are and applies no mixins (access wideners still apply to classes not in it).
     */
    void useCache(ClassCache classCache) {
        this.cache = classCache;
        this.fromCache = classCache != null && classCache.complete();
    }

    void useMixin(IMixinTransformer transformer) {
        this.mixin = transformer;
    }

    boolean isLoaded(String name) {
        return findLoadedClass(name) != null;
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        if (CopperbrewMixinService.isInvalid(name)) {
            throw new ClassNotFoundException(name + " is a mixin class: it is applied to its target, never loaded");
        }
        String path = name.replace('.', '/') + ".class";
        URL url = findResource(path);
        byte[] bytes = null;
        CodeSource source = null;
        if (url != null) {
            try {
                Jar jar = jarOf(url);
                if (jar != null) {
                    bytes = jar.read(path);
                    source = jar.source;
                } else {
                    try (InputStream in = url.openStream()) {
                        bytes = in.readAllBytes();
                    }
                    source = new CodeSource(url, (CodeSigner[]) null);
                }
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
        ClassCache classCache = cache;
        if (fromCache) {
            byte[] cached = classCache.get(name);
            if (cached != null) {
                bytes = cached;
            } else if (bytes != null) {
                bytes = preMixin(name, bytes);
            }
        } else {
            byte[] original = bytes;
            if (bytes != null) {
                bytes = preMixin(name, bytes);
            }
            IMixinTransformer transformer = mixin;
            if (transformer != null) {
                if (bytes == null) {
                    // A class Mixin makes itself (for example to carry arguments between injectors).
                    bytes = transformer.generateClass(MixinEnvironment.getCurrentEnvironment(), name);
                } else {
                    bytes = transformer.transformClassBytes(name, name, bytes);
                }
            }
            if (classCache != null && bytes != null && (original == null || !Arrays.equals(original, bytes))) {
                classCache.put(name, bytes);
            }
        }
        if (bytes == null) {
            throw new ClassNotFoundException(name);
        }
        int dot = name.lastIndexOf('.');
        if (dot > 0 && getDefinedPackage(name.substring(0, dot)) == null) {
            try {
                definePackage(name.substring(0, dot), null, null, null, null, null, null, null);
            } catch (IllegalArgumentException alreadyDefined) {
                // Another thread defined it first.
            }
        }
        return defineClass(name, bytes, 0, bytes.length, source);
    }
}
