package dev.copperbrew.fabric.game;

import com.mojang.datafixers.util.Pair;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.block.state.BlockState;

/**
 * A level's points of interest (portals, beds, workstations), as the mods' code searches them.
 * Horizon offers no search of its own, so these are the ones written while the game runs: a
 * block whose state is a point of interest (vanilla's {@code PoiTypes.forState}), set through the
 * stand-in world, and those a mod adds. Not kept across restarts, and not those the world had
 * before: a mod that finds none does what it does on Java when there is none (a portal mod builds
 * the far side).
 *
 * <p>Allocated without its constructor (vanilla's opens region files); every method used is here.
 */
public class BridgePoi extends PoiManager {
    private Map<BlockPos, Holder<PoiType>> points;

    @SuppressWarnings("unused")
    private BridgePoi() {
        super(null, null, null, false, null, null, null);
        throw new AssertionError("allocated, never constructed");
    }

    private static final Map<String, BridgePoi> BY_DIMENSION = new HashMap<>();

    static synchronized BridgePoi of(String dimension) {
        return BY_DIMENSION.computeIfAbsent(dimension == null ? "minecraft:overworld" : dimension, d -> {
            try {
                BridgePoi made = Allocate.instance(BridgePoi.class);
                made.points = new HashMap<>();
                return made;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("no stand-in points of interest", e);
            }
        });
    }

    /** A block was set: it is, or is no longer, a point of interest. */
    void changed(BlockPos pos, BlockState state) {
        Optional<Holder<PoiType>> type = PoiTypes.forState(state);
        if (type.isPresent()) {
            points.put(pos.immutable(), type.get());
        } else {
            points.remove(pos);
        }
    }

    private Stream<PoiRecord> near(Predicate<Holder<PoiType>> type, BlockPos pos, int radius, boolean square) {
        long r2 = (long) radius * radius;
        return points.entrySet().stream()
                .filter(e -> type.test(e.getValue()))
                .filter(e -> square
                        ? Math.abs(e.getKey().getX() - pos.getX()) <= radius && Math.abs(e.getKey().getZ() - pos.getZ()) <= radius
                        : e.getKey().distSqr(pos) <= r2)
                .map(e -> new PoiRecord(e.getKey(), e.getValue(), () -> { }));
    }

    @Override
    public PoiRecord add(BlockPos pos, Holder<PoiType> type) {
        points.put(pos.immutable(), type);
        return new PoiRecord(pos.immutable(), type, () -> { });
    }

    @Override
    public void remove(BlockPos pos) {
        points.remove(pos);
    }

    @Override
    public long getCountInRange(Predicate<Holder<PoiType>> type, BlockPos pos, int radius, Occupancy occupancy) {
        return near(type, pos, radius, false).count();
    }

    @Override
    public boolean existsAtPosition(net.minecraft.resources.ResourceKey<PoiType> type, BlockPos pos) {
        Holder<PoiType> at = points.get(pos);
        return at != null && at.is(type);
    }

    @Override
    public Stream<PoiRecord> getInSquare(Predicate<Holder<PoiType>> type, BlockPos pos, int radius, Occupancy occupancy) {
        return near(type, pos, radius, true);
    }

    @Override
    public Stream<PoiRecord> getInRange(Predicate<Holder<PoiType>> type, BlockPos pos, int radius, Occupancy occupancy) {
        return near(type, pos, radius, false);
    }

    @Override
    public Stream<PoiRecord> getInChunk(Predicate<Holder<PoiType>> type, net.minecraft.world.level.ChunkPos chunk, Occupancy occupancy) {
        return points.entrySet().stream()
                .filter(e -> type.test(e.getValue()) && (e.getKey().getX() >> 4) == chunk.x() && (e.getKey().getZ() >> 4) == chunk.z())
                .map(e -> new PoiRecord(e.getKey(), e.getValue(), () -> { }));
    }

    @Override
    public Stream<BlockPos> findAll(Predicate<Holder<PoiType>> type, Predicate<BlockPos> filter, BlockPos pos, int radius, Occupancy occupancy) {
        return near(type, pos, radius, false).map(PoiRecord::getPos).filter(filter);
    }

    @Override
    public Stream<Pair<Holder<PoiType>, BlockPos>> findAllWithType(Predicate<Holder<PoiType>> type, Predicate<BlockPos> filter,
            BlockPos pos, int radius, Occupancy occupancy) {
        return near(type, pos, radius, false).filter(r -> filter.test(r.getPos())).map(r -> Pair.of(r.getPoiType(), r.getPos()));
    }

    @Override
    public Stream<Pair<Holder<PoiType>, BlockPos>> findAllClosestFirstWithType(Predicate<Holder<PoiType>> type,
            Predicate<BlockPos> filter, BlockPos pos, int radius, Occupancy occupancy) {
        return findAllWithType(type, filter, pos, radius, occupancy).sorted(Comparator.comparingDouble(p -> p.getSecond().distSqr(pos)));
    }

    @Override
    public Optional<BlockPos> find(Predicate<Holder<PoiType>> type, Predicate<BlockPos> filter, BlockPos pos, int radius, Occupancy occupancy) {
        return findAll(type, filter, pos, radius, occupancy).findFirst();
    }

    @Override
    public Optional<BlockPos> findClosest(Predicate<Holder<PoiType>> type, BlockPos pos, int radius, Occupancy occupancy) {
        return findClosest(type, p -> true, pos, radius, occupancy);
    }

    @Override
    public Optional<Pair<Holder<PoiType>, BlockPos>> findClosestWithType(Predicate<Holder<PoiType>> type, BlockPos pos, int radius,
            Occupancy occupancy) {
        return findAllClosestFirstWithType(type, p -> true, pos, radius, occupancy).findFirst();
    }

    @Override
    public Optional<BlockPos> findClosest(Predicate<Holder<PoiType>> type, Predicate<BlockPos> filter, BlockPos pos, int radius,
            Occupancy occupancy) {
        return findAll(type, filter, pos, radius, occupancy).min(Comparator.comparingDouble(p -> p.distSqr(pos)));
    }

    @Override
    public Optional<BlockPos> take(Predicate<Holder<PoiType>> type, BiPredicate<Holder<PoiType>, BlockPos> filter, BlockPos pos, int radius) {
        return near(type, pos, radius, false).filter(r -> filter.test(r.getPoiType(), r.getPos())).map(PoiRecord::getPos).findFirst();
    }

    @Override
    public Optional<BlockPos> getRandom(Predicate<Holder<PoiType>> type, Predicate<BlockPos> filter, Occupancy occupancy, BlockPos pos,
            int radius, net.minecraft.util.RandomSource random) {
        var all = findAll(type, filter, pos, radius, occupancy).toList();
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(random.nextInt(all.size())));
    }

    @Override
    public boolean release(BlockPos pos) {
        return points.containsKey(pos);
    }

    @Override
    public boolean exists(BlockPos pos, Predicate<Holder<PoiType>> type) {
        Holder<PoiType> at = points.get(pos);
        return at != null && type.test(at);
    }

    @Override
    public Optional<Holder<PoiType>> getType(BlockPos pos) {
        return Optional.ofNullable(points.get(pos));
    }

    @Override
    public int sectionsToVillage(net.minecraft.core.SectionPos pos) {
        return 6;
    }

    @Override
    public void tick(java.util.function.BooleanSupplier hasTime) {
    }

    @Override
    public void checkConsistencyWithBlocks(net.minecraft.core.SectionPos pos, net.minecraft.world.level.chunk.LevelChunkSection section) {
    }

    @Override
    public void ensureLoadedAndValid(net.minecraft.world.level.LevelReader level, BlockPos pos, int radius) {
    }
}
