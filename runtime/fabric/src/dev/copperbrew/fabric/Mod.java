package dev.copperbrew.fabric;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.CustomValue;
import net.fabricmc.loader.api.metadata.ModMetadata;

/** One mod: its jar and what its {@code fabric.mod.json} says. */
final class Mod implements ModContainer, ModMetadata {
    final Path jar;
    final Map<String, Object> json;
    final List<Mod> contained = new ArrayList<>();
    Mod containing;
    private final String id;
    private final Version version;
    private FileSystem fileSystem;

    @SuppressWarnings("unchecked")
    Mod(Path jar, String jsonText) {
        this.jar = jar;
        this.json = (Map<String, Object>) Json.parse(jsonText);
        this.id = String.valueOf(json.get("id"));
        this.version = SimpleVersion.lenient((String) json.get("version"));
    }

    /** The ids this mod's {@code depends} section names. */
    @SuppressWarnings("unchecked")
    List<String> depends() {
        Object d = json.get("depends");
        return d instanceof Map<?, ?> m ? new ArrayList<>(((Map<String, Object>) m).keySet()) : List.of();
    }

    /** Entrypoint definitions of one kind ({@code main}, {@code client}, ...), as written. */
    @SuppressWarnings("unchecked")
    List<String> entrypoints(String kind) {
        List<String> out = new ArrayList<>();
        if (json.get("entrypoints") instanceof Map<?, ?> all && all.get(kind) instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String s) {
                    out.add(s);
                } else if (item instanceof Map<?, ?> m && m.get("value") instanceof String s) {
                    Object adapter = m.get("adapter");
                    out.add(adapter == null || "default".equals(adapter) ? s : adapter + ":" + s);
                }
            }
        }
        return out;
    }

    /** The path of the mod's access widener in its jar, or {@code null}. */
    String accessWidener() {
        return json.get("accessWidener") instanceof String s ? s : null;
    }

    /** The mod's mixin configs for one side ({@code client} or {@code server}). */
    List<String> mixinConfigs(String side) {
        List<String> out = new ArrayList<>();
        if (json.get("mixins") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String s) {
                    out.add(s);
                } else if (item instanceof Map<?, ?> m && m.get("config") instanceof String s) {
                    Object env = m.get("environment");
                    if (env == null || "*".equals(env) || side.equals(env)) {
                        out.add(s);
                    }
                }
            }
        }
        return out;
    }

    // ModContainer

    @Override
    public ModMetadata getMetadata() {
        return this;
    }

    @Override
    public List<Path> getRootPaths() {
        Path root = root();
        return root == null ? List.of() : List.of(root);
    }

    @Override
    public Optional<Path> findPath(String file) {
        Path root = root();
        if (root == null) {
            return Optional.empty();
        }
        Path p = root.resolve(file.startsWith("/") ? file.substring(1) : file);
        return Files.exists(p) ? Optional.of(p) : Optional.empty();
    }

    /** The jar opened as a file system, or {@code null} if that is not possible here. */
    private synchronized Path root() {
        if (fileSystem == null) {
            try {
                fileSystem = FileSystems.newFileSystem(jar, (ClassLoader) null);
            } catch (IOException | RuntimeException e) {
                CopperbrewLoader.warn("cannot open " + jar + " as a file system: " + e);
                return null;
            }
        }
        return fileSystem.getPath("/");
    }

    @Override
    public Optional<ModContainer> getContainingMod() {
        return Optional.ofNullable(containing);
    }

    @Override
    public Collection<ModContainer> getContainedMods() {
        return new ArrayList<>(contained);
    }

    // ModMetadata

    @Override
    public String getType() {
        return containing == null ? "fabric" : "builtin";
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public Version getVersion() {
        return version;
    }

    @Override
    public String getName() {
        Object n = json.get("name");
        return n instanceof String s ? s : id;
    }

    @Override
    public String getDescription() {
        Object d = json.get("description");
        return d instanceof String s ? s : "";
    }

    @Override
    public Optional<String> getIconPath(int size) {
        Object icon = json.get("icon");
        if (icon instanceof String s) {
            return Optional.of(s);
        }
        if (icon instanceof Map<?, ?> m && !m.isEmpty()) {
            // The smallest size not below the one asked for, else the largest.
            String best = null;
            int bestSize = -1;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                int s = Integer.parseInt(String.valueOf(e.getKey()));
                boolean better = bestSize < size ? s > bestSize : s >= size && s < bestSize;
                if (best == null || better) {
                    best = String.valueOf(e.getValue());
                    bestSize = s;
                }
            }
            return Optional.ofNullable(best);
        }
        return Optional.empty();
    }

    @Override
    public boolean containsCustomValue(String key) {
        return json.get("custom") instanceof Map<?, ?> c && c.containsKey(key);
    }

    @Override
    public CustomValue getCustomValue(String key) {
        return json.get("custom") instanceof Map<?, ?> c && c.containsKey(key) ? Cv.of(c.get(key)) : null;
    }

    @Override
    public String toString() {
        return id + " " + version.getFriendlyString();
    }
}
