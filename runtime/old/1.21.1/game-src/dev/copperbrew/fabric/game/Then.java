package dev.copperbrew.fabric.game;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

/** What the bridge asks of 26.3 in a call, as Minecraft 1.21.1 does it. */
final class Then {
    private Then() {
    }

    static String text(CompoundTag tag, String name, String otherwise) {
        return tag.contains(name, Tag.TAG_STRING) ? tag.getString(name) : otherwise;
    }

    static int number(CompoundTag tag, String name, int otherwise) {
        return tag.contains(name, Tag.TAG_ANY_NUMERIC) ? tag.getInt(name) : otherwise;
    }

    static ListTag list(CompoundTag tag, String name) {
        return tag.get(name) instanceof ListTag list ? list : new ListTag();
    }

    /** A block entity's block is gone: a container drops what it holds (its block did that then). */
    static void removed(Level level, BlockPos pos, BlockEntity entity) {
        if (entity instanceof net.minecraft.world.Container container) {
            net.minecraft.world.Containers.dropContents(level, pos, container);
        }
    }

    /** Sets a game rule Horizon names as 26.3 does ("minecraft:keep_inventory"); one 1.21.1 lacks is left. */
    static void rule(GameRules rules, String name, String value) {
        String old = ("minecraft:" + name).replaceFirst("^minecraft:.*:", "").replace("_", "");
        GameRules.visitGameRuleTypes(new GameRules.GameRuleTypeVisitor() {
            @Override
            public <T extends GameRules.Value<T>> void visit(GameRules.Key<T> key, GameRules.Type<T> type) {
                // 26.3 dropped the "do" of doDaylightCycle and its like.
                if (key.getId().equalsIgnoreCase(old) || key.getId().equalsIgnoreCase("do" + old)) {
                    switch ((Object) rules.getRule(key)) {
                        case GameRules.BooleanValue flag -> flag.set(Boolean.parseBoolean(value), null);
                        case GameRules.IntegerValue number -> number.set(Integer.parseInt(value), null);
                        default -> { }
                    }
                }
            }
        });
    }

    /** A click's outcome, as 26.3 names it. */
    static String name(InteractionResult result) {
        return switch (result) {
            case SUCCESS, SUCCESS_NO_ITEM_USED -> "success";
            case CONSUME, CONSUME_PARTIAL -> "consume";
            case FAIL -> "fail";
            case PASS -> "pass";
        };
    }

    static String name(ItemInteractionResult result) {
        return switch (result) {
            case PASS_TO_DEFAULT_BLOCK_INTERACTION -> "try_empty_hand";
            case SKIP_DEFAULT_BLOCK_INTERACTION -> "pass";
            default -> name(result.result());
        };
    }

    static void spawn(BridgeLevel level, BlockPos pos, float angle) {
        ((net.minecraft.world.level.storage.WritableLevelData) level.getLevelData()).setSpawn(pos, angle);
    }

    /** A chunk of a mod's dimension: its shape, then its surface. */
    static void terrain(net.minecraft.world.level.chunk.ChunkGenerator generator, net.minecraft.world.level.chunk.ProtoChunk chunk,
            net.minecraft.world.level.levelgen.RandomState random, net.minecraft.world.level.StructureManager structures,
            net.minecraft.world.level.biome.BiomeManager biomes, net.minecraft.world.level.LevelHeightAccessor height) {
        var empty = net.minecraft.world.level.levelgen.blending.Blender.empty();
        generator.fillFromNoise(empty, random, structures, chunk).join();
        if (generator instanceof net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator noise) {
            noise.buildSurface(chunk, new net.minecraft.world.level.levelgen.WorldGenerationContext(generator, height), random, structures, biomes,
                    HorizonExport.dataRegistries().registryOrThrow(net.minecraft.core.registries.Registries.BIOME), empty);
        }
        // shortcut: no caves carved (nor by 26.3's own bridge), when a mod's dimension needs them
    }
}
