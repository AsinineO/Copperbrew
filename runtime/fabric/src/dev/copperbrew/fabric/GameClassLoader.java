package dev.copperbrew.fabric;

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
import java.util.List;

/**
 * Loads Minecraft and the mods, and applies Copperbrew's {@link Hooks} to the classes they name as
 * those classes load. Only the front end itself is on the VM's own classpath; everything else is
 * passed in {@code copperbrew.fabric.classpath} (entries separated by the platform's path
 * separator), so every game class comes through here and none can load before its hook is ready.
 * Classes without a hook load exactly as a {@link URLClassLoader} loads them.
 */
final class GameClassLoader extends URLClassLoader {
    static {
        registerAsParallelCapable();
    }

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

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        Hooks.Hook hook = Hooks.forClass(name);
        if (hook == null) {
            return super.findClass(name);
        }
        String path = name.replace('.', '/') + ".class";
        URL url = findResource(path);
        if (url == null) {
            throw new ClassNotFoundException(name);
        }
        byte[] bytes;
        CodeSource source = null;
        try {
            URLConnection connection = url.openConnection();
            try (InputStream in = connection.getInputStream()) {
                bytes = in.readAllBytes();
            }
            // Minecraft's jar is signed, and the JVM refuses a class whose signers differ from the
            // rest of its package. The changed class keeps its jar's code source, as the classes
            // loaded beside it have; the JVM does not check signatures against the bytes it defines.
            if (connection instanceof JarURLConnection jar) {
                CodeSigner[] signers = jar.getJarEntry().getCodeSigners();
                source = new CodeSource(jar.getJarFileURL(), signers);
            }
        } catch (IOException e) {
            throw new ClassNotFoundException(name, e);
        }
        byte[] changed = hook.apply(bytes, this);
        int dot = name.lastIndexOf('.');
        if (dot > 0 && getDefinedPackage(name.substring(0, dot)) == null) {
            try {
                definePackage(name.substring(0, dot), null, null, null, null, null, null, null);
            } catch (IllegalArgumentException alreadyDefined) {
                // Another thread defined it first.
            }
        }
        return defineClass(name, changed, 0, changed.length, source);
    }
}
