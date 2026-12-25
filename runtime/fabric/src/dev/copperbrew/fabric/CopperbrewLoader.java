package dev.copperbrew.fabric;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.LanguageAdapterException;
import net.fabricmc.loader.api.MappingResolver;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.ObjectShare;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
import net.fabricmc.loader.impl.metadata.ParseMetadataException;

/**
 * Copperbrew's implementation of {@link FabricLoader}. The Rust side passes the mods as a list file
 * (system property {@code copperbrew.fabric.mods}): one jar per line, optionally followed by a tab
 * and the jar it was bundled in. All of them are already on the classpath. Other properties:
 * {@code copperbrew.fabric.side} ({@code client} or {@code server}) and {@code copperbrew.gameDir}.
 */
public final class CopperbrewLoader implements FabricLoader, MappingResolver {
    private static CopperbrewLoader instance;

    private final Map<String, Mod> mods = new LinkedHashMap<>();
    private final EnvType side;
    private final Path gameDir;
    private final List<String> warnings = new ArrayList<>();
    private final Map<String, LanguageAdapter> adapters = new HashMap<>();
    private final ObjectShare share = share();

    private CopperbrewLoader(EnvType side, Path gameDir) {
        this.side = side;
        this.gameDir = gameDir;
    }

    public static synchronized CopperbrewLoader instance() {
        if (instance == null) {
            String sideName = System.getProperty("copperbrew.fabric.side", "client");
            EnvType side = "server".equalsIgnoreCase(sideName) ? EnvType.SERVER : EnvType.CLIENT;
            Path gameDir = Paths.get(System.getProperty("copperbrew.gameDir", ".")).toAbsolutePath();
            CopperbrewLoader loader = new CopperbrewLoader(side, gameDir);
            instance = loader;
            loader.discover(System.getProperty("copperbrew.fabric.mods"));
        }
        return instance;
    }

    private static ObjectShare share() {
        try {
            var made = Class.forName("net.fabricmc.loader.impl.ObjectShareImpl").getDeclaredConstructor();
            made.setAccessible(true);
            return (ObjectShare) made.newInstance();
        } catch (ReflectiveOperationException e) {
            throw new LinkageError("Fabric Loader's object share", e);
        }
    }

    static void warn(String message) {
        if (instance != null) {
            instance.warnings.add(message);
        }
    }

    List<String> warnings() {
        return warnings;
    }

    private void discover(String listFile) {
        if (listFile == null) {
            warn("copperbrew.fabric.mods is not set: no mods");
            return;
        }
        Map<Path, Mod> byJar = new HashMap<>();
        Map<Mod, Path> parents = new HashMap<>();
        List<String> lines;
        try {
            lines = Files.readAllLines(Paths.get(listFile), StandardCharsets.UTF_8);
        } catch (IOException e) {
            warn("cannot read " + listFile + ": " + e);
            return;
        }
        for (String line : lines) {
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.split("\t");
            Path jar = Paths.get(parts[0]);
            String json = read(jar, "fabric.mod.json");
            if (json == null) {
                continue;
            }
            Mod mod;
            try {
                mod = new Mod(jar, json);
            } catch (ParseMetadataException | RuntimeException e) {
                warn(jar.getFileName() + ": fabric.mod.json: " + e.getMessage());
                continue;
            }
            if (mods.containsKey(mod.getId())) {
                warn("mod " + mod.getId() + " is in " + mods.get(mod.getId()).jar.getFileName()
                        + " and " + jar.getFileName() + "; using the first");
                continue;
            }
            mods.put(mod.getId(), mod);
            byJar.put(jar, mod);
            if (parts.length > 1) {
                parents.put(mod, Paths.get(parts[1]));
            }
        }
        for (Map.Entry<Mod, Path> e : parents.entrySet()) {
            Mod parent = byJar.get(e.getValue());
            if (parent != null) {
                e.getKey().containing = parent;
                parent.contained.add(e.getKey());
            }
        }
        // Mods Fabric Loader itself provides.
        for (String[] builtin : new String[][] {{"java", System.getProperty("java.specification.version")},
                {"fabricloader", "0.19.5"}, {"minecraft", System.getProperty("copperbrew.minecraft", "26.3")}}) {
            if (!mods.containsKey(builtin[0])) {
                String json = "{\"schemaVersion\":1,\"id\":\"" + builtin[0] + "\",\"version\":\"" + builtin[1] + "\",\"name\":\""
                        + builtin[0] + "\"}";
                try {
                    mods.put(builtin[0], new Mod("minecraft".equals(builtin[0]) ? gameJar() : Paths.get(builtin[0]), json));
                } catch (ParseMetadataException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        // provides: other ids a mod answers to.
        for (Mod mod : new ArrayList<>(mods.values())) {
            if (mod.json.get("provides") instanceof List<?> provides) {
                for (Object p : provides) {
                    mods.putIfAbsent(String.valueOf(p), mod);
                }
            }
        }
    }

    /** Minecraft itself, whose data some mods read as they would a mod's: first of what the game runs with. */
    private static Path gameJar() {
        return Paths.get(System.getProperty("copperbrew.fabric.classpath", "minecraft").split(java.io.File.pathSeparator)[0]);
    }

    /** Every mod's access widener, read into one set of rules. */
    AccessWidener accessWideners() {
        AccessWidener widener = new AccessWidener();
        for (Mod mod : ordered()) {
            String path = mod.accessWidener();
            if (path == null) {
                continue;
            }
            String text = read(mod.jar, path);
            if (text == null) {
                warn(mod.getId() + ": access widener " + path + " not found");
                continue;
            }
            try {
                widener.add(text, mod.getId() + "/" + path);
            } catch (RuntimeException e) {
                warn(mod.getId() + ": " + e.getMessage());
            }
        }
        return widener;
    }

    static String read(Path jar, String entry) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry e = zip.getEntry(entry);
            if (e == null) {
                return null;
            }
            try (InputStream in = zip.getInputStream(e)) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            warn("cannot read " + entry + " from " + jar + ": " + e);
            return null;
        }
    }

    /** The mods, each once, with every mod after the mods it depends on. */
    List<Mod> ordered() {
        List<Mod> out = new ArrayList<>();
        java.util.Set<Mod> seen = new java.util.HashSet<>();
        for (Mod mod : mods.values()) {
            visit(mod, out, seen);
        }
        return out;
    }

    private void visit(Mod mod, List<Mod> out, java.util.Set<Mod> seen) {
        if (!seen.add(mod)) {
            return;
        }
        for (String dep : mod.depends()) {
            Mod d = mods.get(dep);
            if (d != null) {
                visit(d, out, seen);
            }
        }
        // Bundled mods first, as their parent usually needs them.
        for (Mod c : mod.contained) {
            visit(c, out, seen);
        }
        out.add(mod);
    }

    /**
     * Creates the object a definition names: a class, or a class's static field. One with an adapter
     * ({@code kotlin:some.Entry}, as {@link Mod#entrypoints} writes it) is that adapter's to create.
     */
    <T> T create(Mod mod, String definition, Class<T> type) throws ReflectiveOperationException {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) {
            loader = ClassLoader.getSystemClassLoader();
        }
        int colon = definition.indexOf(':');
        if (colon >= 0 && !definition.startsWith("::", colon)) {
            String name = definition.substring(0, colon);
            LanguageAdapter adapter = adapters.get(name);
            if (adapter == null) {
                for (Mod m : mods.values()) {
                    if (m.json.get("languageAdapters") instanceof Map<?, ?> all && all.get(name) instanceof String c) {
                        adapter = (LanguageAdapter) Class.forName(c, true, loader).getDeclaredConstructor().newInstance();
                        adapters.put(name, adapter);
                        break;
                    }
                }
            }
            if (adapter == null) {
                throw new UnsupportedOperationException("no mod provides the language adapter " + name);
            }
            try {
                return adapter.create(mod, definition.substring(colon + 1), type);
            } catch (LanguageAdapterException e) {
                throw new ReflectiveOperationException(e);
            }
        }
        String className = definition;
        String member = null;
        int sep = definition.indexOf("::");
        if (sep >= 0) {
            className = definition.substring(0, sep);
            member = definition.substring(sep + 2);
        }
        Class<?> c = Class.forName(className, true, loader);
        Object object;
        if (member == null) {
            if (!type.isAssignableFrom(c)) {
                throw new ClassCastException(className + " does not implement " + type.getName());
            }
            object = c.getDeclaredConstructor().newInstance();
        } else {
            object = member(c, member, type, definition);
        }
        return type.cast(object);
    }

    /**
     * {@code Class::member}: a static field holding the entrypoint, or a method, which then becomes
     * the entrypoint type's one abstract method (as a method reference would).
     */
    private static Object member(Class<?> c, String name, Class<?> type, String definition)
            throws ReflectiveOperationException {
        for (Field f : c.getDeclaredFields()) {
            if (f.getName().equals(name)) {
                if (!Modifier.isStatic(f.getModifiers())) {
                    throw new UnsupportedOperationException(definition + " is not a static field");
                }
                f.setAccessible(true);
                return f.get(null);
            }
        }
        Method target = null;
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals(name)) {
                if (target != null) {
                    throw new UnsupportedOperationException(definition + " names more than one method");
                }
                target = m;
            }
        }
        if (target == null) {
            throw new NoSuchMethodException(definition + ": no such field or method");
        }
        if (!type.isInterface()) {
            throw new UnsupportedOperationException(definition + ": " + type.getName() + " is not an interface");
        }
        target.setAccessible(true);
        Object receiver = Modifier.isStatic(target.getModifiers()) ? null : c.getDeclaredConstructor().newInstance();
        Method method = target;
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, called, args) -> {
            if (called.getDeclaringClass() == Object.class) {
                return switch (called.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> definition;
                };
            }
            try {
                return method.invoke(receiver, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    // FabricLoader

    @Override
    public <T> List<T> getEntrypoints(String key, Class<T> type) {
        List<T> out = new ArrayList<>();
        for (EntrypointContainer<T> c : getEntrypointContainers(key, type)) {
            out.add(c.getEntrypoint());
        }
        return out;
    }

    @Override
    public <T> List<EntrypointContainer<T>> getEntrypointContainers(String key, Class<T> type) {
        List<EntrypointContainer<T>> out = new ArrayList<>();
        for (Mod mod : ordered()) {
            for (String definition : mod.entrypoints(key)) {
                T value;
                try {
                    value = create(mod, definition, type);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    // Fabric Loader throws here; a missing optional integration should not stop the
                    // others, so Copperbrew reports it and goes on.
                    warn("entrypoint " + key + " " + definition + " of " + mod.getId() + ": " + e);
                    continue;
                }
                out.add(new EntrypointContainer<>() {
                    @Override
                    public T getEntrypoint() {
                        return value;
                    }

                    @Override
                    public ModContainer getProvider() {
                        return mod;
                    }

                    @Override
                    public String getDefinition() {
                        return definition;
                    }
                });
            }
        }
        return out;
    }

    @Override
    public <T> void invokeEntrypoints(String key, Class<T> type, Consumer<? super T> invoker) {
        getEntrypoints(key, type).forEach(invoker);
    }

    @Override
    public ObjectShare getObjectShare() {
        return share;
    }

    @Override
    public MappingResolver getMappingResolver() {
        return this;
    }

    @Override
    public Optional<ModContainer> getModContainer(String id) {
        return Optional.ofNullable(mods.get(id));
    }

    @Override
    public Collection<ModContainer> getAllMods() {
        return new ArrayList<>(new java.util.LinkedHashSet<>(mods.values()));
    }

    @Override
    public boolean isModLoaded(String id) {
        return mods.containsKey(id);
    }

    @Override
    public boolean isDevelopmentEnvironment() {
        return false;
    }

    @Override
    public EnvType getEnvironmentType() {
        return side;
    }

    @Override
    public String getRawGameVersion() {
        return mods.get("minecraft").getMetadata().getVersion().getFriendlyString();
    }

    @Override
    @Deprecated
    public File getGameDirectory() {
        return getGameDir().toFile();
    }

    @Override
    @Deprecated
    public File getConfigDirectory() {
        return getConfigDir().toFile();
    }

    @Override
    @Deprecated
    public Object getGameInstance() {
        return null;
    }

    @Override
    public Path getGameDir() {
        return gameDir;
    }

    @Override
    public Path getConfigDir() {
        Path config = gameDir.resolve("config");
        try {
            Files.createDirectories(config);
        } catch (IOException e) {
            warn("cannot create " + config + ": " + e);
        }
        return config;
    }

    @Override
    public String[] getLaunchArguments(boolean sanitize) {
        return new String[0];
    }

    // MappingResolver: Minecraft 26.x ships its real names, so every mapping is the identity.

    @Override
    public Collection<String> getNamespaces() {
        return List.of("named", "official", "intermediary");
    }

    @Override
    public String getCurrentRuntimeNamespace() {
        return "named";
    }

    @Override
    public String mapClassName(String namespace, String className) {
        return className;
    }

    @Override
    public String unmapClassName(String targetNamespace, String className) {
        return className;
    }

    @Override
    public String mapFieldName(String namespace, String owner, String name, String descriptor) {
        return name;
    }

    @Override
    public String mapMethodName(String namespace, String owner, String name, String descriptor) {
        return name;
    }
}
