package dev.copperbrew.fabric;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Classes as access wideners and Mixin left them, saved on the first start so later starts load
 * them as they are and never start Mixin. The cache belongs to one set of inputs: the game and mod
 * jars, the front end and its libraries (each by path, size and modification time), the mod list
 * and the side; any change starts a new cache. A cache counts only once the first start has
 * finished: every class any mixin targets has been patched (Mixin's audit force-loads them), and
 * the classes MixinExtras makes for itself are saved with them.
 *
 * <p>Layout: {@code DIR/<key>/classes/<internal name>.class}, {@code DIR/<key>/mixinextras/...}
 * for MixinExtras' classes, and {@code DIR/<key>/complete} once the cache is whole.
 */
final class ClassCache {
    private final Path root;
    private final Path classes;
    private final Path extras;
    private final boolean complete;
    /** For a complete cache, the classes in it, listed once: most classes are not, and asking the
     *  file system about each costs more than loading it (a tenth of a start on the JVM). */
    private final Set<String> saved;

    private ClassCache(Path root) {
        this.root = root;
        this.classes = root.resolve("classes");
        this.extras = root.resolve("mixinextras");
        this.complete = Files.exists(root.resolve("complete"));
        this.saved = complete ? new HashSet<>(classNames()) : null;
    }

    /**
     * World generation helpers (started beside the bridge's main process, at the same moment) only
     * read a finished cache: the main process fills it, and two processes clearing and writing one
     * folder would delete each other's files.
     */
    private static final boolean READ_ONLY = Boolean.getBoolean("copperbrew.bridge.helper");

    /** The cache for this start's inputs, under {@code dir}; a cache left unfinished is cleared. */
    static ClassCache open(Path dir, List<String> inputs) {
        Path root = dir.resolve(key(inputs));
        ClassCache cache = new ClassCache(root);
        if (!cache.complete && !READ_ONLY) {
            delete(root);
        }
        return cache;
    }

    /** Whether a finished cache is there, so this start can skip Mixin. */
    boolean complete() {
        return complete;
    }

    Path root() {
        return root;
    }

    byte[] get(String className) {
        String internal = className.replace('.', '/');
        if (saved != null && !saved.contains(internal)) {
            return null;
        }
        Path file = classes.resolve(internal + ".class");
        try {
            return Files.exists(file) ? Files.readAllBytes(file) : null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void put(String className, byte[] bytes) {
        write(classes.resolve(className.replace('.', '/') + ".class"), bytes);
    }

    /** Internal names of every class saved so far. */
    List<String> classNames() {
        if (!Files.isDirectory(classes)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(classes)) {
            return files.filter(p -> p.toString().endsWith(".class"))
                    .map(p -> {
                        String rel = classes.relativize(p).toString().replace(File.separatorChar, '/');
                        return rel.substring(0, rel.length() - ".class".length());
                    })
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void putExtra(String internalName, byte[] bytes) {
        write(extras.resolve(internalName + ".class"), bytes);
    }

    /** MixinExtras' saved classes, by internal name. */
    List<Path> extras() {
        if (!Files.isDirectory(extras)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(extras)) {
            return files.filter(p -> p.toString().endsWith(".class")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String extraName(Path file) {
        String rel = extras.relativize(file).toString().replace(File.separatorChar, '/');
        return rel.substring(0, rel.length() - ".class".length());
    }

    /** Marks the cache whole: later starts with the same inputs use it. */
    void finish() {
        write(root.resolve("complete"), "complete\n".getBytes(StandardCharsets.UTF_8));
    }

    private static void write(Path file, byte[] bytes) {
        if (READ_ONLY) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + "." + Thread.currentThread().threadId() + ".tmp");
            Files.write(tmp, bytes);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void delete(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A short hash of the inputs: each a file (path, size, time) or plain text. */
    private static String key(List<String> inputs) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (String input : inputs) {
                sha.update(input.getBytes(StandardCharsets.UTF_8));
                File f = new File(input);
                if (f.isFile()) {
                    sha.update(("|" + f.length() + "|" + f.lastModified()).getBytes(StandardCharsets.UTF_8));
                }
                sha.update((byte) 0);
            }
            return HexFormat.of().formatHex(sha.digest(), 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
