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
    /** Every file under the root, by identifier, Minecraft's first: built on the first listing. */
    private Map<Identifier, List<URL>> files;

    BridgeResources() {
        this("assets");
    }

    BridgeResources(String root) {
        this.root = root;
    }

    private String path(Identifier id) {
        return root + "/" + id.getNamespace() + "/" + id.getPath();
    }

    private synchronized Map<Identifier, List<URL>> files() {
        if (files != null) {
            return files;
        }
        Map<Identifier, List<URL>> found = new java.util.LinkedHashMap<>();
        URL[] urls = sources != null ? sources.toArray(URL[]::new)
                : loader instanceof java.net.URLClassLoader u ? u.getURLs() : new URL[0];
        for (URL url : urls) {
            try {
                java.nio.file.Path where = java.nio.file.Path.of(url.toURI());
                if (java.nio.file.Files.isDirectory(where)) {
                    java.nio.file.Path base = where.resolve(root);
                    if (java.nio.file.Files.isDirectory(base)) {
                        try (Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(base)) {
                            for (java.nio.file.Path file : (Iterable<java.nio.file.Path>) walk.filter(java.nio.file.Files::isRegularFile)::iterator) {
                                add(found, base.relativize(file).toString().replace('\\', '/'), file.toUri().toURL());
                            }
                        }
                    }
                } else if (java.nio.file.Files.isRegularFile(where)) {
                    try (java.util.jar.JarFile jar = new java.util.jar.JarFile(where.toFile())) {
                        String prefix = root + "/";
                        for (java.util.jar.JarEntry entry : Collections.list(jar.entries())) {
                            String name = entry.getName();
                            if (name.startsWith(prefix) && !entry.isDirectory()) {
                                add(found, name.substring(prefix.length()), new URL("jar:" + where.toUri() + "!/" + name));
                            }
                        }
                    }
                }
            } catch (Exception e) {
                // A loader entry that is not a readable file or folder holds no resources.
            }
        }
        files = found;
        return found;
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

    /** {@code relative} is {@code namespace/path}. */
    private static void add(Map<Identifier, List<URL>> found, String relative, URL url) {
        int slash = relative.indexOf('/');
        if (slash <= 0) {
            return;
        }
        Identifier id = Identifier.tryBuild(relative.substring(0, slash), relative.substring(slash + 1));
        if (id != null) {
            found.computeIfAbsent(id, k -> new ArrayList<>()).add(url);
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
