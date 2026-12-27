package dev.copperbrew.fabric.game;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * What mods keep on chunks: NeoForge's data attachments, Forge's capabilities. The bridge's chunks are short-lived
 * copies, so each place in a dimension has one owner of that data, whose copies share it until Horizon
 * unloads the chunk; it is saved beside the mods' other data.
 * shortcut: data given while a helper makes land is not kept, and Fabric's own attachments are not saved; do when a mod needs it
 */
final class ChunkData {
    private ChunkData() {
    }

    private static final String FILE = "chunk_data.dat";
    /** The fields that hold it, empty on Fabric. */
    private static final List<Field> FIELDS = fields();
    private static final Map<String, Map<Long, BridgeChunk>> OWNERS = new ConcurrentHashMap<>();
    /** That of chunks no copy has asked for since the world opened, or since they were unloaded. */
    private static final Map<String, Map<Long, CompoundTag>> SAVED = new ConcurrentHashMap<>();
    private static boolean failed;

    private static List<Field> fields() {
        List<Field> found = new ArrayList<>();
        for (Class<?> c = LevelChunk.class; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (field.getName().equals("attachmentHolder") || field.getName().equals("capProvider")
                        || c.getSimpleName().equals("CapabilityProvider") && !Modifier.isStatic(field.getModifiers())) {
                    field.setAccessible(true);
                    found.add(field);
                }
            }
        }
        return found;
    }

    private static long key(int x, int z) {
        return x & 0xFFFFFFFFL | (long) z << 32;
    }

    /** Gives a new copy the data of its place. */
    static void share(BridgeChunk copy, BridgeLevel level, int x, int z) {
        if (FIELDS.isEmpty() || failed) {
            return;
        }
        String dimension = level.dimension().identifier().toString();
        try {
            var owners = OWNERS.computeIfAbsent(dimension, d -> new ConcurrentHashMap<>());
            BridgeChunk owner = owners.get(key(x, z));
            if (owner == null) {
                owner = BridgeChunk.create(level, x, z);
                make(owner);
                owners.put(key(x, z), owner);
                CompoundTag saved = SAVED.getOrDefault(dimension, Map.of()).get(key(x, z));
                if (saved != null) {
                    call(owner, "readAttachmentsFromNBT", "readCapsFromNBT", saved);
                }
            }
            owner.forgetAll(); // it is the mods' to keep, what it copied is not
            for (Field field : FIELDS) {
                field.set(copy, field.get(owner));
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            failed = true;
            System.err.println("Copperbrew: chunks go without the mods' data: " + (e.getCause() == null ? e : e.getCause()));
        }
    }

    /** Does what the chunk's constructor would have: the holders, empty, and the mods asked what they add. */
    private static void make(BridgeChunk chunk) throws ReflectiveOperationException {
        for (Field field : FIELDS) {
            if (field.getName().equals("attachmentHolder")) {
                field.set(chunk, field.getType().getConstructors()[0].newInstance(chunk));
            } else if (field.getName().equals("capProvider")) {
                Object provider = field.getType().getConstructor(Class.class, field.getType().getConstructors()[0].getParameterTypes()[1])
                        .newInstance(LevelChunk.class, chunk);
                field.set(chunk, provider);
                provider.getClass().getMethod("initInternal").invoke(provider);
            } else if (field.getName().equals("baseClass")) {
                field.set(chunk, LevelChunk.class);
            } else if (field.getName().equals("valid")) {
                field.set(chunk, true);
            }
        }
        for (Class<?> c = LevelChunk.class; c != Object.class; c = c.getSuperclass()) {
            if (c.getSimpleName().equals("CapabilityProvider")) {
                Method gather = c.getDeclaredMethod("gatherCapabilities");
                gather.setAccessible(true);
                gather.invoke(chunk);
            }
        }
    }

    /** NeoForge's or Forge's own reading or writing, given the registries where it wants them. */
    private static Object call(BridgeChunk chunk, String neo, String forge, CompoundTag tag) throws ReflectiveOperationException {
        for (Method method : LevelChunk.class.getMethods()) {
            if (method.getName().equals(neo) || method.getName().equals(forge)) {
                Object[] with = new Object[method.getParameterCount()];
                for (int i = 0; i < with.length; i++) {
                    with[i] = method.getParameterTypes()[i] == CompoundTag.class ? tag : BridgeServer.current().registryAccess();
                }
                return method.invoke(chunk, with);
            }
        }
        return null;
    }

    private static CompoundTag written(BridgeChunk chunk) {
        try {
            return call(chunk, "writeAttachmentsToNBT", "writeCapsToNBT", null) instanceof CompoundTag tag && !tag.isEmpty() ? tag : null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: a chunk's data was not saved: " + (e.getCause() == null ? e : e.getCause()));
            return null;
        }
    }

    /** Horizon let go of a chunk. */
    static void unloaded(String dimension, int x, int z) {
        var owners = OWNERS.get(dimension);
        BridgeChunk owner = owners == null ? null : owners.remove(key(x, z));
        if (owner != null) {
            keep(dimension, key(x, z), owner);
        }
    }

    private static void keep(String dimension, long at, BridgeChunk owner) {
        CompoundTag tag = written(owner);
        SAVED.computeIfAbsent(dimension, d -> new ConcurrentHashMap<>()).compute(at, (key, was) -> tag);
    }

    static void open(Path folder) throws IOException {
        OWNERS.clear();
        SAVED.clear();
        Path file = folder.resolve(FILE);
        if (FIELDS.isEmpty() || !Files.exists(file)) {
            return;
        }
        CompoundTag root = net.minecraft.nbt.NbtIo.readCompressed(file, net.minecraft.nbt.NbtAccounter.unlimitedHeap());
        for (Tag each : root.getListOrEmpty("chunks")) {
            if (each instanceof CompoundTag tag && tag.get("data") instanceof CompoundTag data) {
                SAVED.computeIfAbsent(tag.getStringOr("dimension", ""), d -> new ConcurrentHashMap<>())
                        .put(key(tag.getIntOr("x", 0), tag.getIntOr("z", 0)), data);
            }
        }
    }

    static void save(Path folder) throws IOException {
        if (FIELDS.isEmpty() || folder == null) {
            return;
        }
        OWNERS.forEach((dimension, owners) -> owners.forEach((at, owner) -> keep(dimension, at, owner)));
        ListTag list = new ListTag();
        SAVED.forEach((dimension, chunks) -> chunks.forEach((at, data) -> {
            CompoundTag tag = new CompoundTag();
            tag.putString("dimension", dimension);
            tag.putInt("x", at.intValue());
            tag.putInt("z", (int) (at >> 32));
            tag.put("data", data);
            list.add(tag);
        }));
        CompoundTag root = new CompoundTag();
        root.put("chunks", list);
        Path file = folder.resolve(FILE);
        net.minecraft.nbt.NbtIo.writeCompressed(root, file);
    }
}
