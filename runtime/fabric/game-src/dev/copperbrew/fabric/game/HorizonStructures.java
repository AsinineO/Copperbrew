package dev.copperbrew.fabric.game;

import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;

/**
 * The structures Horizon made, for mods asking what a place is part of (a village, a stronghold).
 * shortcut: a start's box and pieces are only the place asked about, until a mod needs their real extent.
 */
final class HorizonStructures extends StructureManager {
    private final BridgeLevel level;

    HorizonStructures(BridgeLevel level) {
        super(null, null, null);
        this.level = level;
    }

    private List<Holder.Reference<Structure>> at(BlockPos pos, boolean piece) {
        var known = registryAccess().lookupOrThrow(Registries.STRUCTURE);
        return level.structuresAt(pos, piece).stream().flatMap(id -> known.get(Identifier.parse(id)).stream()).toList();
    }

    private static StructureStart start(List<Holder.Reference<Structure>> found, Predicate<Holder<Structure>> matching, BlockPos pos) {
        for (var structure : found) {
            if (matching.test(structure)) {
                return new StructureStart(structure.value(), new ChunkPos(pos.getX() >> 4, pos.getZ() >> 4), 0,
                        new PiecesContainer(List.of(new Place(pos))));
            }
        }
        return StructureStart.INVALID_START;
    }

    @Override
    public StructureStart getStructureWithPieceAt(BlockPos pos, Predicate<Holder<Structure>> matching) {
        return start(at(pos, true), matching, pos);
    }

    @Override
    public StructureStart getStructureWithPieceAt(int x, int y, int z, Structure structure) {
        return getStructureWithPieceAt(new BlockPos(x, y, z), s -> s.value() == structure);
    }

    @Override
    public StructureStart getStructureAt(BlockPos pos, Structure structure) {
        return start(at(pos, false), s -> s.value() == structure, pos);
    }

    @Override
    public StructureStart getStructureAt(BlockPos pos, net.minecraft.core.HolderSet<Structure> structures) {
        return start(at(pos, false), structures::contains, pos);
    }

    @Override
    public Map<Structure, it.unimi.dsi.fastutil.longs.LongSet> getAllStructuresAt(int x, int y, int z) {
        BlockPos pos = new BlockPos(x, y, z);
        Map<Structure, it.unimi.dsi.fastutil.longs.LongSet> out = new java.util.HashMap<>();
        at(pos, false).forEach(s -> out.put(s.value(), it.unimi.dsi.fastutil.longs.LongSet.of(ChunkPos.pack(x >> 4, z >> 4))));
        return out;
    }

    @Override
    public List<StructureStart> startsForStructure(int x, int z, Predicate<Structure> matching) {
        return List.of();
    }

    @Override
    public boolean shouldGenerateStructures() {
        return true;
    }

    @Override
    public net.minecraft.core.RegistryAccess registryAccess() {
        return HorizonExport.dataRegistries();
    }

    private static final class Place extends StructurePiece {
        Place(BlockPos pos) {
            super(StructurePieceType.JIGSAW, 0, new BoundingBox(pos));
        }

        @Override
        protected void addAdditionalSaveData(net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext context,
                net.minecraft.nbt.CompoundTag tag) {
        }

        @Override
        public void postProcess(net.minecraft.world.level.WorldGenLevel level, StructureManager structures,
                net.minecraft.world.level.chunk.ChunkGenerator generator, net.minecraft.util.RandomSource random, BoundingBox box,
                ChunkPos chunk, BlockPos pos) {
        }
    }
}
