package dev.copperbrew.compat;

import com.mojang.serialization.Codec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.ItemAbility;
import net.neoforged.neoforge.registries.NewDatapackRegistryEvent;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.fluid.FluidResource;
import net.neoforged.neoforge.transfer.fluid.FluidUtil;

/** What NeoForge 26.1 had and 26.3 does not (see {@link Gone}). */
public final class GoneNeoForge {
    private GoneNeoForge() {
    }

    public static ModConfig.Type get_Type_static_COMMON() {
        return ModConfig.Type.LOCAL;
    }

    public static ModConfig.Type get_Type_static_SERVER() {
        return ModConfig.Type.SYNCED;
    }

    public static ItemAbility byName_ItemAbilities(String name) {
        return ItemAbility.get(name);
    }

    public static <T> void dataPackRegistry(NewDatapackRegistryEvent event, ResourceKey<Registry<T>> key, Codec<T> codec) {
        event.worldRegistry(key, codec);
    }

    public static <T> void dataPackRegistry(NewDatapackRegistryEvent event, ResourceKey<Registry<T>> key, Codec<T> codec, Codec<T> sent) {
        if (sent == null) {
            event.worldRegistry(key, codec);
        } else {
            event.worldRegistry(key, codec, sent);
        }
    }

    public static boolean FluidUtil_static_interactWithFluidHandler(Player player, InteractionHand hand, BlockPos pos,
            ResourceHandler<FluidResource> tank) {
        return FluidUtil.interactWithFluidHandler(player, hand, pos, tank, null);
    }
}
