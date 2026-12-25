package dev.copperbrew.compat;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import java.util.Optional;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.Feature;

/**
 * What a mod's own feature extends: 26.1's features were set up from outside, by a configuration;
 * 26.3's come set up. This one is the type that is registered, a {@link Configured} is a feature.
 */
public abstract class OldFeature<FC extends FeatureConfiguration> implements Feature, OldType {
    private final MapCodec<Configured<FC>> configured;

    public OldFeature(Codec<FC> config) {
        // The data file holds the configuration's fields beside the type (scripts/old_data.py).
        MapCodec<FC> fields = config instanceof MapCodec.MapCodecCodec<FC> map ? map.codec() : MapCodec.assumeMapUnsafe(config);
        configured = fields.xmap(c -> new Configured<>(this, c), Configured::config);
    }

    public abstract boolean place(FeaturePlaceContext<FC> context);

    public boolean place(FC config, WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin) {
        return level.ensureCanWrite(origin) && place(new FeaturePlaceContext<>(Optional.empty(), level, generator, random, origin, config));
    }

    public MapCodec<Configured<FC>> configuredCodec() {
        return configured;
    }

    @Override
    public MapCodec<? extends Feature> codec() {
        return configured;
    }

    /** Not set up, it can only be a feature that needs nothing. */
    @Override
    @SuppressWarnings("unchecked")
    public boolean place(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin) {
        return place((FC) NoneFeatureConfiguration.INSTANCE, level, generator, random, origin);
    }

    /** What 26.1 called a configured feature. */
    public record Configured<FC extends FeatureConfiguration>(OldFeature<FC> feature, FC config) implements Feature {
        @Override
        @SuppressWarnings("unchecked")
        public MapCodec<? extends Feature> codec() {
            return (MapCodec<? extends Feature>) OldType.codecOf(feature);
        }

        @Override
        public boolean place(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin) {
            return feature.place(config, level, generator, random, origin);
        }

        @Override
        @SuppressWarnings("unchecked")
        public Stream<Holder<Feature>> getSubFeatures() {
            return (Stream<Holder<Feature>>) config.getSubFeatures();
        }
    }
}
