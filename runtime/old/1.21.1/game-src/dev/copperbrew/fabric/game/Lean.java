package dev.copperbrew.fabric.game;

import com.google.common.collect.ForwardingTable;
import com.google.common.collect.HashBasedTable;
import com.google.common.collect.Table;
import com.mojang.blaze3d.platform.NativeImage;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateHolder;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Gives back what a game that never draws its world does not need, once it has loaded: the block
 * models' quads go to a file and come back when asked for, block states share one table of their
 * neighbours per block, and the shapes for hiding faces and the textures' pixels go.
 * Private fields are found by their type, whose name every version and loader agrees on.
 */
public final class Lean {
    private Lean() {
    }

    public static void now() {
        long before = System.nanoTime();
        step("block states", Lean::states);
        step("models", () -> Quads.page(Path.of(System.getProperty("copperbrew.gameDir", "."), "quads.bin")));
        step("textures", Lean::textures);
        step("drawing buffers", Lean::buffers);
        System.out.println("Copperbrew: made lean in " + (System.nanoTime() - before) / 1_000_000 + " ms");
    }

    interface Step {
        String run() throws Exception;
    }

    private static void step(String what, Step step) {
        try {
            System.out.println("Copperbrew: " + what + ": " + step.run());
        } catch (Exception | LinkageError e) {
            System.out.println("Copperbrew: " + what + " left as they are: " + e);
        }
    }

    /** The first instance field of {@code owner} of exactly this type, or null. */
    private static Field field(Class<?> owner, Class<?> type) {
        for (Field field : owner.getDeclaredFields()) {
            if (field.getType() == type && !Modifier.isStatic(field.getModifiers())) {
                field.setAccessible(true);
                return field;
            }
        }
        return null;
    }

    // Block states

    private static String states() throws ReflectiveOperationException {
        Field table = field(StateHolder.class, Table.class);
        Field cache = null;
        Field occlusion = null;
        for (Field f : BlockBehaviour.BlockStateBase.class.getDeclaredFields()) {
            Field shapes = f.getType().getEnclosingClass() == BlockBehaviour.BlockStateBase.class
                    ? field(f.getType(), VoxelShape[].class) : null;
            if (shapes != null) {
                f.setAccessible(true);
                cache = f;
                occlusion = shapes;
            }
        }
        Field faces = field(VoxelShape.class, VoxelShape[].class);
        int shared = 0;
        int hidden = 0;
        for (Block block : BuiltInRegistries.BLOCK) {
            List<BlockState> states = block.getStateDefinition().getPossibleStates();
            Grid grid = table != null && states.size() > 1 ? Grid.of(states) : null;
            for (int i = 0; i < states.size(); i++) {
                if (grid != null && table.get(states.get(i)) != null) {
                    table.set(states.get(i), new Neighbours(grid, i));
                    shared++;
                }
                Object known = cache == null ? null : cache.get(states.get(i));
                if (known != null) {
                    hidden += occlusion.get(known) == null ? 0 : 1;
                    occlusion.set(known, null); // the game works them out where they are missing
                }
                try {
                    BlockState state = states.get(i);
                    faces.set(state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), null);
                    faces.set(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), null);
                    faces.set(state.getOcclusionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), null);
                } catch (RuntimeException e) {
                    // A shape that needs a real world: it keeps its faces.
                }
            }
        }
        return shared + " share their neighbours' tables, " + hidden + " lost their hidden faces";
    }

    /** A block's states in the order they were made: the first property changes slowest. */
    record Grid(Object[] states, Property<?>[] properties, List<?>[] values, int[] strides) {
        /** Null where the states are not in that order. */
        static Grid of(List<BlockState> states) {
            Property<?>[] properties = states.get(0).getValues().keySet().toArray(new Property<?>[0]);
            java.util.Arrays.sort(properties, java.util.Comparator.comparing(Property::getName));
            List<?>[] values = new List<?>[properties.length];
            int[] strides = new int[properties.length];
            int stride = 1;
            for (int p = properties.length - 1; p >= 0; p--) {
                values[p] = List.copyOf(properties[p].getPossibleValues());
                strides[p] = stride;
                stride *= values[p].size();
            }
            if (stride != states.size()) {
                return null;
            }
            for (int i = 0; i < stride; i++) {
                for (int p = 0; p < properties.length; p++) {
                    if (!values[p].get(i / strides[p] % values[p].size()).equals(states.get(i).getValue(properties[p]))) {
                        return null;
                    }
                }
            }
            return new Grid(states.toArray(), properties, values, strides);
        }
    }

    /** One state's neighbours: the state with one property changed, found by counting in the block's grid. */
    static final class Neighbours extends ForwardingTable<Object, Object, Object> {
        private final Grid grid;
        private final int index;

        Neighbours(Grid grid, int index) {
            this.grid = grid;
            this.index = index;
        }

        @Override
        public Object get(Object property, Object value) {
            for (int p = 0; p < grid.properties.length; p++) {
                if (grid.properties[p].equals(property)) {
                    int own = index / grid.strides[p] % grid.values[p].size();
                    int other = grid.values[p].indexOf(value);
                    return other < 0 || other == own ? null : grid.states[index + (other - own) * grid.strides[p]];
                }
            }
            return null;
        }

        /** All of them as a table, for whoever wants more than one. */
        @Override
        protected Table<Object, Object, Object> delegate() {
            Table<Object, Object, Object> all = HashBasedTable.create();
            for (int p = 0; p < grid.properties.length; p++) {
                for (Object value : grid.values[p]) {
                    Object state = get(grid.properties[p], value);
                    if (state != null) {
                        all.put(grid.properties[p], value, state);
                    }
                }
            }
            return all;
        }
    }

    // Models

    /** The quads of every loaded block and item model, in a file. */
    static final class Quads {
        private static final int INTS = 32;
        private static final int RECORD = INTS + 1;
        private static ByteBuffer[] parts;
        private static final int PER_PART = 1 << 21;
        /** One quad of each kind (sprite, side, tint, shading), with the vertices left out. */
        private static final List<BakedQuad> KINDS = new ArrayList<>();
        private static final Map<List<Object>, Integer> KNOWN = new HashMap<>();

        static String page(Path file) throws Exception {
            Field registry = field(net.minecraft.client.resources.model.ModelManager.class, Map.class);
            Map<?, ?> models = (Map<?, ?>) registry.get(Minecraft.getInstance().getModelManager());
            int alike = parts(models);
            int[] count = {0};
            try (FileChannel out = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer block = ByteBuffer.allocateDirect(RECORD * 4 * 4096);
                List<Runnable> changes = new ArrayList<>();
                Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
                ArrayDeque<Object> todo = new ArrayDeque<>(models.values());
                Map<Class<?>, Field[]> fields = new HashMap<>();
                Map<List<?>, List<BakedQuad>> paged = new IdentityHashMap<>();
                while (!todo.isEmpty()) {
                    Object model = todo.poll();
                    if (model == null || !seen.add(model)) {
                        continue;
                    }
                    for (Field f : fields.computeIfAbsent(model.getClass(), Quads::holders)) {
                        Object held = f.get(model);
                        List<BakedQuad> moved = f.getType() == List.class ? move(held, out, block, count, paged) : null;
                        if (moved != null) {
                            changes.add(() -> set(f, model, moved));
                        } else if (f.getType() == Map.class && held instanceof Map<?, ?> map && !map.isEmpty()
                                && map.keySet().iterator().next() instanceof Direction && map.values().iterator().next() instanceof List<?>) {
                            Map<Direction, Object> sides = new EnumMap<>(Direction.class);
                            for (var side : map.entrySet()) {
                                List<BakedQuad> quads = move(side.getValue(), out, block, count, paged);
                                sides.put((Direction) side.getKey(), quads != null ? quads : side.getValue());
                            }
                            changes.add(() -> set(f, model, sides));
                        } else {
                            follow(held, todo, 0);
                        }
                    }
                }
                block.flip();
                while (block.hasRemaining()) {
                    out.write(block);
                }
                parts = new ByteBuffer[(count[0] + PER_PART - 1) / PER_PART];
                for (int i = 0; i < parts.length; i++) {
                    long at = (long) i * PER_PART * RECORD * 4;
                    parts[i] = out.map(FileChannel.MapMode.READ_ONLY, at, Math.min((long) PER_PART * RECORD * 4, out.size() - at));
                }
                changes.forEach(Runnable::run); // only now that every quad can be read back
            }
            KNOWN.clear();
            return alike + " share their parts, " + count[0] + " quads of " + KINDS.size() + " kinds in " + file;
        }

        /** Models put together from parts hold their conditions once per block, not once per state. */
        private static int parts(Map<?, ?> models) throws IllegalAccessException {
            Field parts = field(net.minecraft.client.resources.model.MultiPartBakedModel.class, List.class);
            Map<List<Object>, Object> known = new HashMap<>();
            int shared = 0;
            for (var entry : models.entrySet()) {
                if (entry.getValue() != null && entry.getValue().getClass() == net.minecraft.client.resources.model.MultiPartBakedModel.class) {
                    List<Object> key = new ArrayList<>();
                    key.add(entry.getKey().toString().split("#")[0]); // the block: a condition is about its properties
                    for (Object part : (List<?>) parts.get(entry.getValue())) {
                        key.add(((org.apache.commons.lang3.tuple.Pair<?, ?>) part).getRight());
                    }
                    Object first = known.putIfAbsent(key, parts.get(entry.getValue()));
                    if (first != null) {
                        parts.set(entry.getValue(), first);
                        shared++;
                    }
                }
            }
            return shared;
        }

        private static void set(Field field, Object owner, Object value) {
            try {
                field.set(owner, value);
            } catch (IllegalAccessException e) {
                // A record's, say: it keeps what it has.
            }
        }

        private static Field[] holders(Class<?> type) {
            List<Field> all = new ArrayList<>();
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && !f.getType().isPrimitive()) {
                        try {
                            f.setAccessible(true);
                            all.add(f);
                        } catch (RuntimeException e) {
                            // Closed to us.
                        }
                    }
                }
            }
            return all.toArray(new Field[0]);
        }

        /** Models inside what a model holds: itself, in a collection, or beside a condition or weight. */
        private static void follow(Object held, ArrayDeque<Object> todo, int depth) {
            if (held instanceof BakedModel) {
                todo.add(held);
            } else if (depth < 3 && held instanceof Collection<?> all && !(held instanceof Paged)) {
                all.forEach(one -> follow(one, todo, depth + 1));
            } else if (depth < 3 && held instanceof Map<?, ?> map) {
                map.values().forEach(one -> follow(one, todo, depth + 1));
            } else if (depth > 0 && held instanceof org.apache.commons.lang3.tuple.Pair<?, ?> pair) {
                follow(pair.getRight(), todo, 3);
            } else if (depth > 0 && held instanceof net.minecraft.util.random.WeightedEntry) {
                todo.add(held);
            }
        }

        private static List<BakedQuad> move(Object held, FileChannel out, ByteBuffer block, int[] count, Map<List<?>, List<BakedQuad>> paged)
                throws java.io.IOException {
            if (!(held instanceof List<?> list) || list.isEmpty() || held instanceof Paged) {
                return null;
            }
            List<BakedQuad> known = paged.get(list);
            if (known != null) {
                return known;
            }
            for (Object one : list) {
                if (one == null || one.getClass() != BakedQuad.class || ((BakedQuad) one).getVertices().length != INTS) {
                    return null;
                }
            }
            int at = count[0];
            for (Object one : list) {
                BakedQuad quad = (BakedQuad) one;
                if (!block.hasRemaining()) {
                    block.flip();
                    while (block.hasRemaining()) {
                        out.write(block);
                    }
                    block.clear();
                }
                block.putInt(KNOWN.computeIfAbsent(kind(quad), k -> {
                    KINDS.add(copy(quad, new int[0]));
                    return KINDS.size() - 1;
                }));
                for (int v : quad.getVertices()) {
                    block.putInt(v);
                }
                count[0]++;
            }
            List<BakedQuad> moved = new Paged(at, list.size());
            paged.put(list, moved);
            return moved;
        }

        private static List<Object> kind(BakedQuad q) {
            return java.util.Arrays.asList(q.getSprite(), q.getDirection(), q.getTintIndex(), q.isShade(), q.hasAmbientOcclusion());
        }

        private static BakedQuad copy(BakedQuad q, int[] vertices) {
            return new BakedQuad(vertices, q.getTintIndex(), q.getDirection(), q.getSprite(), q.isShade(), q.hasAmbientOcclusion());
        }

        static BakedQuad read(int index) {
            ByteBuffer part = parts[index / PER_PART];
            int at = index % PER_PART * RECORD * 4;
            int[] vertices = new int[INTS];
            for (int i = 0; i < INTS; i++) {
                vertices[i] = part.getInt(at + 4 + i * 4);
            }
            return copy(KINDS.get(part.getInt(at)), vertices);
        }
    }

    /** Quads that live in the file; the ones last asked for are kept while there is memory. */
    static final class Paged extends AbstractList<BakedQuad> implements RandomAccess {
        private final int at;
        private final int size;
        private java.lang.ref.SoftReference<BakedQuad[]> read;

        Paged(int at, int size) {
            this.at = at;
            this.size = size;
        }

        @Override
        public BakedQuad get(int i) {
            BakedQuad[] all = read == null ? null : read.get();
            if (all == null) {
                all = new BakedQuad[size];
                for (int q = 0; q < size; q++) {
                    all[q] = Quads.read(at + q);
                }
                read = new java.lang.ref.SoftReference<>(all);
            }
            return all[i];
        }

        @Override
        public int size() {
            return size;
        }
    }

    // Textures

    /** The atlases leave the graphics card and the smaller copies of each sprite go; nothing is shown in this window. */
    /** What the world's chunks would be drawn with, one set for each core: this world is never drawn. */
    private static String buffers() throws Exception {
        Class<?> kind;
        try {
            kind = Class.forName("net.minecraft.client.renderer.SectionBufferBuilderPool");
        } catch (ClassNotFoundException absent) {
            return "none kept in this version";
        }
        var all = Minecraft.getInstance().renderBuffers();
        java.util.Queue<?> free = (java.util.Queue<?>) field(kind, java.util.Queue.class).get(field(all.getClass(), kind).get(all));
        int count = free.size();
        for (Object pack : free) {
            ((AutoCloseable) pack).close();
        }
        free.clear();
        return count + " let go";
    }

    private static String textures() throws ReflectiveOperationException {
        var manager = Minecraft.getInstance().getTextureManager();
        long[] pixels = {0, 0};
        for (Field f : manager.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            f.setAccessible(true);
            Object held = f.get(manager);
            if (held instanceof Set<?> animated) {
                animated.clear();
            } else if (held instanceof Map<?, ?> byPath) {
                for (Object texture : byPath.values()) {
                    if (texture instanceof TextureAtlas atlas) {
                        atlas.releaseId();
                        for (Object sprite : ((Map<?, ?>) field(TextureAtlas.class, Map.class).get(atlas)).values()) {
                            drop(sprite, pixels);
                        }
                    }
                }
            }
        }
        return (pixels[0] >> 18) + " MB of smaller sprites let go, " + (pixels[1] >> 18) + " MB kept";
    }

    private static void drop(Object sprite, long[] pixels) throws ReflectiveOperationException {
        Object contents = ((TextureAtlasSprite) sprite).contents();
        Field images = field(contents instanceof TextureAtlasSprite ? TextureAtlasSprite.class : contents.getClass(), NativeImage[].class);
        NativeImage[] all = images == null ? null : (NativeImage[]) images.get(contents);
        for (int i = 0; all != null && i < all.length; i++) {
            if (all[i] == null) {
                continue;
            }
            pixels[i == 0 ? 1 : 0] += (long) all[i].getWidth() * all[i].getHeight();
            if (i > 0) {
                all[i].close();
            }
        }
        if (all != null && all.length > 1) {
            images.set(contents, new NativeImage[] {all[0]});
        }
    }
}
