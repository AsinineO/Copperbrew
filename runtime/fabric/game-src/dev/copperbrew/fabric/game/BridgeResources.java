package dev.copperbrew.fabric.game;

import java.io.IOException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;

/**
 * Resources as mods read them: Minecraft's jar and the mods' jars as the default packs, in load
 * order (a mod's file over Minecraft's). {@code assets} for the client, {@code data} for the server
 * (tags). Listing reads the jars' entries once.
 */
public final class BridgeResources implements net.minecraft.server.packs.resources.CloseableResourceManager {
    private final ClassLoader loader = BridgeResources.class.getClassLoader();

    /** This, saying it holds a server's data where Fabric API asks: only to such a one does it add the mods' own data readers. */
    net.minecraft.server.packs.resources.CloseableResourceManager serverData() {
        for (String kind : new String[] {"net.fabricmc.fabric.impl.resource.FabricMultiPackResourceManager",
            "net.fabricmc.fabric.impl.resource.loader.FabricLifecycledResourceManager"}) {
            try {
                return (net.minecraft.server.packs.resources.CloseableResourceManager) java.lang.reflect.Proxy.newProxyInstance(loader,
                        new Class<?>[] {net.minecraft.server.packs.resources.CloseableResourceManager.class, Class.forName(kind)}, (self, method, args) -> {
                            if (method.getReturnType() == net.minecraft.server.packs.PackType.class) {
                                return net.minecraft.server.packs.PackType.SERVER_DATA;
                            }
                            try {
                                return method.invoke(this, args);
                            } catch (java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            } catch (ClassNotFoundException anotherLoader) {
                // the next, or none
            }
        }
        return this;
    }

    /**
     * The jars and folders resources come from, lowest first, when the front end names them (FML's
     * class loader is no list of jars): Minecraft's, the loader's own, then the mods'. Null: the
     * class loader's entries.
     */
    private static volatile List<URL> sources;

    public static void useSources(List<java.nio.file.Path> paths) {
        List<URL> urls = new ArrayList<>();
        for (java.nio.file.Path p : paths) {
            try {
                urls.add(p.toUri().toURL());
            } catch (java.net.MalformedURLException e) {
                throw new IllegalArgumentException(p.toString(), e);
            }
        }
        sources = List.copyOf(urls);
    }
    private final String root;
    /**
     * Every file under each root, by identifier, Minecraft's first: built on the first listing and
     * shared by every manager of that root (the jars do not change while the game runs).
     */
    private static final Map<String, Map<Identifier, List<URL>>> INDEXES = new java.util.concurrent.ConcurrentHashMap<>();

    BridgeResources() {
        this("assets");
    }

    BridgeResources(String root) {
        this.root = root;
    }

    private String path(Identifier id) {
        return root + "/" + id.getNamespace() + "/" + id.getPath();
    }

    private Map<Identifier, List<URL>> files() {
        // Keyed by the jar list too: an index made before the front end named its jars is not reused after.
        String key = root + "|" + System.identityHashCode(sources);
        Map<Identifier, List<URL>> files = INDEXES.get(key);
        if (files != null) {
            return files;
        }
        synchronized (INDEXES) {
            return INDEXES.computeIfAbsent(key, k -> index());
        }
    }

    /** Builds the index of a root once, ahead of its first use (in the background). */
    static void prepare(String root) {
        if (sources != null) {
            new BridgeResources(root).files();
        }
    }

    private Map<Identifier, List<URL>> index() {
        long started = System.nanoTime();
        Map<Identifier, List<URL>> found = new java.util.LinkedHashMap<>();
        URL[] urls = sources != null ? sources.toArray(URL[]::new)
                : loader instanceof java.net.URLClassLoader u ? u.getURLs() : new URL[0];
        for (URL url : urls) {
            Map<Identifier, URL> own = new java.util.LinkedHashMap<>();
            try {
                java.nio.file.Path where = java.nio.file.Path.of(url.toURI());
                if (java.nio.file.Files.isDirectory(where)) {
                    java.nio.file.Path meta = where.resolve("pack.mcmeta");
                    for (String prefix : prefixes(java.nio.file.Files.isRegularFile(meta) ? java.nio.file.Files.newInputStream(meta) : null)) {
                        java.nio.file.Path base = where.resolve(prefix);
                        if (java.nio.file.Files.isDirectory(base)) {
                            // Each file's address is made from the folder's, without asking Windows about
                            // every file (Path.toUri does), which made indexing a large folder slow.
                            java.net.URI folder = base.toUri();
                            java.nio.file.Files.walkFileTree(base, new java.nio.file.SimpleFileVisitor<>() {
                                @Override
                                public java.nio.file.FileVisitResult visitFile(java.nio.file.Path file, java.nio.file.attribute.BasicFileAttributes attributes)
                                        throws IOException {
                                    if (attributes.isRegularFile()) {
                                        String relative = base.relativize(file).toString().replace('\\', '/');
                                        try {
                                            add(own, relative, folder.resolve(new java.net.URI(null, null, relative, null)).toURL());
                                        } catch (java.net.URISyntaxException e) {
                                            add(own, relative, file.toUri().toURL());
                                        }
                                    }
                                    return java.nio.file.FileVisitResult.CONTINUE;
                                }
                            });
                        }
                    }
                } else if (java.nio.file.Files.isRegularFile(where)) {
                    try (java.util.jar.JarFile jar = new java.util.jar.JarFile(where.toFile())) {
                        java.util.zip.ZipEntry meta = jar.getEntry("pack.mcmeta");
                        for (String prefix : prefixes(meta == null ? null : jar.getInputStream(meta))) {
                            for (java.util.jar.JarEntry entry : Collections.list(jar.entries())) {
                                String name = entry.getName();
                                if (name.startsWith(prefix) && !entry.isDirectory()) {
                                    add(own, name.substring(prefix.length()), new URL("jar:" + where.toUri() + "!/" + name));
                                }
                            }
                        }
                    }
                }
            } catch (Exception e) {
                // A loader entry that is not a readable file or folder holds no resources.
            }
            own.forEach((id, file) -> found.computeIfAbsent(id, k -> new ArrayList<>()).add(file));
        }
        if (Boolean.getBoolean("copperbrew.debug.resources")) {
            System.err.println("Copperbrew: " + root + " index, " + found.size() + " files, " + (System.nanoTime() - started) / 1_000_000 + " ms");
        }
        return found;
    }

    /**
     * The file is broken: the one below it counts from now on, or else {@code nothing}, a file that
     * stands for it where others name it. False when there is no more to be done about it.
     */
    boolean leaveOut(Identifier file, String nothing, List<String> warnings, String why) {
        Map<Identifier, List<URL>> files = files();
        List<URL> at = files.getOrDefault(file, new ArrayList<>());
        if (at.isEmpty() ? nothing == null : at.getLast().getProtocol().equals("copperbrew")) {
            return false;
        }
        String from = at.isEmpty() ? "no mod" : pack(at.removeLast()).packId();
        if (at.isEmpty() && nothing != null) {
            try {
                at.add(URL.of(java.net.URI.create("copperbrew:nothing"), new java.net.URLStreamHandler() {
                    @Override
                    protected java.net.URLConnection openConnection(URL url) {
                        return new java.net.URLConnection(url) {
                            @Override
                            public void connect() {
                            }

                            @Override
                            public java.io.InputStream getInputStream() {
                                return new java.io.ByteArrayInputStream(nothing.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            }
                        };
                    }
                }));
            } catch (java.net.MalformedURLException e) {
                throw new IllegalStateException(e);
            }
            files.put(file, at);
        } else if (at.isEmpty()) {
            files.remove(file);
        }
        warnings.add("left out " + file + " of " + from + ": " + why);
        return true;
    }

    private static final Map<String, PackResources> PACKS = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The pack a file came from, named after its jar: Minecraft's loaders name the pack in errors
     * and logs ({@code packId()}); nothing else of it is read.
     */
    static PackResources pack(URL url) {
        String where = url.toString();
        int bang = where.indexOf("!/");
        String jar = bang > 0 ? where.substring(0, bang) : where;
        String id = jar.substring(jar.lastIndexOf('/') + 1);
        return PACKS.computeIfAbsent(id, name -> (PackResources) java.lang.reflect.Proxy.newProxyInstance(
                PackResources.class.getClassLoader(), new Class<?>[] {PackResources.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "packId", "toString" -> name;
                    case "hashCode" -> name.hashCode();
                    case "equals" -> proxy == args[0];
                    case "isBuiltin" -> true;
                    case "knownPackInfo" -> Optional.empty();
                    case "close" -> null;
                    default -> throw new UnsupportedOperationException("pack " + name + ": " + method.getName());
                }));
    }

    /**
     * Where a pack keeps its files: the root's own folder, then those of its overlays (folders of
     * files for some versions of the game) that are for this game, each over the ones before.
     */
    private List<String> prefixes(java.io.InputStream meta) throws IOException {
        List<String> prefixes = new ArrayList<>(List.of(root + "/"));
        if (meta == null) {
            return prefixes;
        }
        try (java.io.Reader reader = new java.io.InputStreamReader(meta, java.nio.charset.StandardCharsets.UTF_8)) {
            var type = root.equals("data") ? net.minecraft.server.packs.PackType.SERVER_DATA : net.minecraft.server.packs.PackType.CLIENT_RESOURCES;
            var json = com.google.gson.JsonParser.parseReader(reader).getAsJsonObject().get("overlays");
            if (json != null) {
                net.minecraft.server.packs.OverlayMetadataSection.codecForPackType(type).parse(com.mojang.serialization.JsonOps.INSTANCE, json)
                        .ifSuccess(section -> section.overlaysForVersion(net.minecraft.SharedConstants.getCurrentVersion().packVersion(type))
                                .forEach(folder -> prefixes.add(folder + "/" + root + "/")));
            }
        } catch (RuntimeException e) {
            // Not a pack description the game would read either: the pack's own files alone.
        }
        return prefixes;
    }

    /** {@code relative} is {@code namespace/path}. */
    private static void add(Map<Identifier, URL> found, String relative, URL url) {
        int slash = relative.indexOf('/');
        if (slash <= 0) {
            return;
        }
        Identifier id = Identifier.tryBuild(relative.substring(0, slash), relative.substring(slash + 1));
        if (id != null) {
            found.put(id, url);
        }
    }

    @Override
    public Optional<Resource> getResource(Identifier id) {
        List<Resource> stack = getResourceStack(id);
        return stack.isEmpty() ? Optional.empty() : Optional.of(stack.getLast());
    }

    @Override
    public List<Resource> getResourceStack(Identifier id) {
        List<Resource> found = new ArrayList<>();
        if (sources != null) {
            for (URL url : files().getOrDefault(id, List.of())) {
                found.add(new Resource(pack(url), url::openStream));
            }
            return found;
        }
        try {
            Enumeration<URL> urls = loader.getResources(path(id));
            List<URL> all = Collections.list(urls);
            Collections.reverse(all);
            for (URL url : all) {
                found.add(new Resource(pack(url), url::openStream));
            }
        } catch (IOException e) {
            return List.of();
        }
        return found;
    }

    @Override
    public Set<String> getNamespaces() {
        Set<String> namespaces = new java.util.TreeSet<>();
        files().keySet().forEach(id -> namespaces.add(id.getNamespace()));
        return namespaces;
    }

    @Override
    public Map<Identifier, Resource> listResources(String folder, ResourceManager.Selector filter) {
        Map<Identifier, Resource> found = new java.util.TreeMap<>();
        listResourceStacks(folder, filter).forEach((id, stack) -> found.put(id, stack.getLast()));
        return found;
    }

    @Override
    public Map<Identifier, List<Resource>> listResourceStacks(String folder, ResourceManager.Selector filter) {
        Map<Identifier, List<Resource>> found = new java.util.TreeMap<>();
        String prefix = folder.endsWith("/") ? folder : folder + "/";
        files().forEach((id, urls) -> {
            if (id.getPath().startsWith(prefix) && filter.isIncluded(id)) {
                List<Resource> stack = new ArrayList<>();
                for (URL url : urls) {
                    stack.add(new Resource(pack(url), url::openStream));
                }
                found.put(id, stack);
            }
        });
        return found;
    }

    @Override
    public Stream<PackResources> listPacks() {
        return Stream.empty();
    }

    /** Nothing to close: the data is read from the loaded jars. */
    @Override
    public void close() {
    }
}
