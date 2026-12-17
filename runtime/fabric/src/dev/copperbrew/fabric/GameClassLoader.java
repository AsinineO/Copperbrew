package dev.copperbrew.fabric;

import dev.copperbrew.fabric.mixin.CopperbrewMixinService;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.util.ArrayList;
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

    private GameClassLoader(URL[] urls, ClassLoader parent) {
        super("copperbrew-game", urls, parent);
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
        return new GameClassLoader(urls.toArray(URL[]::new), GameClassLoader.class.getClassLoader());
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
                URLConnection connection = url.openConnection();
                try (InputStream in = connection.getInputStream()) {
                    bytes = in.readAllBytes();
                }
                // Minecraft's jar is signed, but classes changed by access wideners and Mixin, and
                // classes Mixin makes itself, cannot keep a signature, and the JVM refuses a package
                // whose classes are signed differently. As Fabric Loader does, every game class is
                // defined unsigned, from its jar's location.
                URL location = connection instanceof JarURLConnection jar ? jar.getJarFileURL() : url;
                source = new CodeSource(location, (CodeSigner[]) null);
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
