package dev.copperbrew.fabric;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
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
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.fabricmc.loader.impl.metadata.DependencyOverrides;
import net.fabricmc.loader.impl.metadata.ModMetadataParser;
import net.fabricmc.loader.impl.metadata.ParseMetadataException;
import net.fabricmc.loader.impl.metadata.VersionOverrides;

/** One mod: its jar and what its {@code fabric.mod.json} says. */
final class Mod implements ModContainer {
    final Path jar;
    final Map<String, Object> json;
    final List<Mod> contained = new ArrayList<>();
    Mod containing;
    private final ModMetadata metadata;
    private FileSystem fileSystem;

    @SuppressWarnings("unchecked")
    Mod(Path jar, String jsonText) throws ParseMetadataException {
        this.jar = jar;
        this.json = (Map<String, Object>) Json.parse(jsonText);
        this.metadata = ModMetadataParser.parseMetadata(new ByteArrayInputStream(jsonText.getBytes(StandardCharsets.UTF_8)),
                jar.toString(), List.of(), new VersionOverrides(), new DependencyOverrides(jar.resolveSibling("none")), false);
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
        return metadata;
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

    @Override
    public ModOrigin getOrigin() {
        return new ModOrigin() {
            @Override
            public Kind getKind() {
                return containing == null ? Kind.PATH : Kind.NESTED;
            }

            @Override
            public List<Path> getPaths() {
                if (containing != null) {
                    throw new UnsupportedOperationException("kind NESTED doesn't have paths");
                }
                return List.of(jar);
            }

            @Override
            public String getParentModId() {
                if (containing == null) {
                    throw new UnsupportedOperationException("kind PATH doesn't have a parent mod");
                }
                return containing.getId();
            }

            @Override
            public String getParentSubLocation() {
                if (containing == null) {
                    throw new UnsupportedOperationException("kind PATH doesn't have a parent sub-location");
                }
                return "META-INF/jars/" + jar.getFileName();
            }
        };
    }

    @Override
    @Deprecated
    public Path getRootPath() {
        return root();
    }

    @Override
    @Deprecated
    public Path getPath(String file) {
        Path root = root();
        return root == null ? null : root.resolve(file);
    }

    String getId() {
        return metadata.getId();
    }

    @Override
    public String toString() {
        return getId() + " " + metadata.getVersion().getFriendlyString();
    }
}
