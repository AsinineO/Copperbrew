package dev.copperbrew.compat;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/** What a mod's own structure processor extends: 26.1 also gave it the block as the template has it. */
public abstract class OldStructureProcessor implements StructureProcessor {
    protected abstract OldType.Processor getType();

    public StructureTemplate.StructureBlockInfo processBlock(LevelReader level, BlockPos target, BlockPos reference,
            StructureTemplate.StructureBlockInfo original, StructureTemplate.StructureBlockInfo processed, StructurePlaceSettings settings) {
        return processed;
    }

    @Override
    public StructureTemplate.StructureBlockInfo processBlock(LevelReader level, BlockPos target, BlockPos reference, BlockPos inTemplate,
            StructureTemplate.StructureBlockInfo processed, StructurePlaceSettings settings) {
        return processBlock(level, target, reference, new StructureTemplate.StructureBlockInfo(inTemplate, processed.state(), processed.nbt()),
                processed, settings);
    }

    @Override
    @SuppressWarnings("unchecked")
    public MapCodec<? extends StructureProcessor> codec() {
        return (MapCodec<? extends StructureProcessor>) OldType.codecOf(getType());
    }
}
