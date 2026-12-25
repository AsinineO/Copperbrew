package dev.copperbrew.compat;

import com.mojang.datafixers.Products;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.Optional;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.neoforged.neoforge.common.loot.IGlobalLootModifier;
import net.neoforged.neoforge.common.loot.LootModifier;

/** What a mod's own loot modifier extends: it takes a list of conditions, 26.3 has one or none. */
public abstract class OldLootModifier extends LootModifier {
    protected final LootItemCondition[] conditions;

    protected OldLootModifier(LootItemCondition[] conditions, int priority) {
        super(one(conditions), priority);
        this.conditions = conditions;
    }

    private static Optional<Holder<LootItemCondition>> one(LootItemCondition[] all) {
        return switch (all.length) {
            case 0 -> Optional.empty();
            case 1 -> Optional.of(Holder.direct(all[0]));
            default -> Optional.of(Holder.direct(AllOfCondition.allOf(HolderSet.direct(Holder::direct, all))));
        };
    }

    public static <T extends OldLootModifier> Products.P2<RecordCodecBuilder.Mu<T>, LootItemCondition[], Integer> instead_LootModifier_static_codecStart(
            RecordCodecBuilder.Instance<T> instance) {
        return instance.group(
                LootItemCondition.CODEC.optionalFieldOf("condition").<LootItemCondition[]>xmap(
                        c -> c.map(h -> new LootItemCondition[] {h.value()}).orElseGet(() -> new LootItemCondition[0]),
                        OldLootModifier::one).forGetter(m -> m.conditions),
                Codec.INT.optionalFieldOf("priority", IGlobalLootModifier.DEFAULT_PRIORITY).forGetter(m -> m.priority));
    }
}
