package dev.copperbrew.compat;

import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.MapLike;
import com.mojang.serialization.RecordBuilder;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;

/**
 * What a mod registers as the type of a feature, a placement modifier, a structure processor...:
 * Minecraft 26.1 kept an object with a codec there, 26.3 keeps the codec itself. Once the mods have
 * registered, {@link #settle} puts the codecs in place; the mod's own code still gets its object
 * back, because the translator asks {@link #cast} wherever that code casts to one.
 */
public interface OldType {
    MapCodec<?> codec();

    // Each kind its own, as some mods tell what they register by its class.

    interface StateProvider extends OldType {
    }

    interface Modifier extends OldType {
    }

    interface Placement extends OldType {
    }

    interface Processor extends OldType {
    }

    /** One of the game's own. */
    record Known(MapCodec<?> codec) implements StateProvider, Modifier, Placement, Processor {
    }

    /** What stands in the registry for a mod's type: its codec, which remembers it. */
    final class TypeCodec<T> extends MapCodec<T> {
        private final Object type;
        private final MapCodec<T> codec;

        @SuppressWarnings("unchecked")
        TypeCodec(OldType type) {
            this.type = type;
            this.codec = (MapCodec<T>) type.codec();
        }

        @Override
        public <O> Stream<O> keys(DynamicOps<O> ops) {
            return codec.keys(ops);
        }

        @Override
        public <O> DataResult<T> decode(DynamicOps<O> ops, MapLike<O> input) {
            return codec.decode(ops, input);
        }

        @Override
        public <O> RecordBuilder<O> encode(T input, DynamicOps<O> ops, RecordBuilder<O> prefix) {
            return codec.encode(input, ops, prefix);
        }
    }

    static Object cast(Object o) {
        return o instanceof TypeCodec<?> c ? c.type : o instanceof MapCodec<?> codec ? new Known(codec) : o;
    }

    /** The codec of a thing whose type is {@code type}: the registered one, by which its name is found. */
    static MapCodec<?> codecOf(OldType type) {
        return Settled.CODECS.getOrDefault(type, null) instanceof MapCodec<?> settled ? settled : type.codec();
    }

    final class Settled {
        static final Map<OldType, MapCodec<?>> CODECS = new java.util.IdentityHashMap<>();

        private Settled() {
        }
    }

    /** Puts the codec in the place of every old type in the registries. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static void settle() throws ReflectiveOperationException {
        Method bind = Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
        bind.setAccessible(true);
        Field[] byValue = {MappedRegistry.class.getDeclaredField("byValue"), MappedRegistry.class.getDeclaredField("toId")};
        for (Field f : byValue) {
            f.setAccessible(true);
        }
        for (Registry<?> registry : BuiltInRegistries.REGISTRY) {
            if (!(registry instanceof MappedRegistry)) {
                continue;
            }
            for (Holder.Reference<?> holder : List.copyOf(registry.listElements().toList())) {
                if (holder.value() instanceof OldType type) {
                    TypeCodec<?> codec = new TypeCodec<>(type);
                    Settled.CODECS.put(type, codec);
                    for (Field f : byValue) {
                        Map map = (Map) f.get(registry);
                        map.put(codec, map.remove(type));
                    }
                    bind.invoke(holder, codec);
                }
            }
        }
    }
}
