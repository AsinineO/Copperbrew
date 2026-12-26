package dev.copperbrew.compat;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.SequencedSet;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CookingFuel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.providers.number.ints.ResolvableInt;

/** How long items burn, as 26.1's levels told it; since 26.3 each item says so itself. */
public final class FuelValues {
    private final Level level;

    FuelValues(Level level) {
        this.level = level;
    }

    public boolean isFuel(ItemStack stack) {
        return stack.has(DataComponents.COOKING_FUEL);
    }

    public SequencedSet<Item> fuelItems() {
        SequencedSet<Item> fuels = new LinkedHashSet<>();
        BuiltInRegistries.ITEM.stream().filter(item -> isFuel(item.getDefaultInstance())).forEach(fuels::add);
        return fuels;
    }

    public int burnDuration(ItemStack stack) {
        if (!isFuel(stack)) {
            return 0;
        }
        if (!(level instanceof ServerLevel server)) {
            return AbstractFurnaceBlockEntity.BURN_TIME_STANDARD;
        }
        LootContext context = new LootContext.Builder(new LootParams.Builder(server).create(LootContextParamSets.EMPTY)).create(Optional.empty());
        return ResolvableInt.getFromItem(stack, DataComponents.COOKING_FUEL, CookingFuel::burnTime, context, 0);
    }
}
