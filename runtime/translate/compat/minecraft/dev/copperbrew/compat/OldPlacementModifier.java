package dev.copperbrew.compat;

import com.mojang.serialization.MapCodec;
import java.util.function.Consumer;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;

/** What a mod's own placement modifier extends: it answers with a stream, 26.3 hands places on one by one. */
public abstract class OldPlacementModifier implements PlacementModifier {
    public abstract Stream<BlockPos> getPositions(PlacementContext context, RandomSource random, BlockPos origin);

    public abstract OldType.Modifier type();

    @Override
    public void modify(PlacementContext context, RandomSource random, BlockPos origin, Consumer<BlockPos> next) {
        getPositions(context, random, origin).forEach(next);
    }

    @Override
    @SuppressWarnings("unchecked")
    public MapCodec<? extends PlacementModifier> codec() {
        return (MapCodec<? extends PlacementModifier>) OldType.codecOf(type());
    }
}
