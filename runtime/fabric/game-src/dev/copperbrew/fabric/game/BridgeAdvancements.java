package dev.copperbrew.fabric.game;

import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.server.PlayerAdvancements;

/**
 * A player's advancements as the mods' code sees them: an empty record (Horizon keeps the real one),
 * whose grants and takings go to Horizon's player. Allocated without a constructor, like the list.
 */
public class BridgeAdvancements extends PlayerAdvancements {
    BridgePlayer owner; // null for a mod's own fake player: nobody in Horizon to tell

    @SuppressWarnings("unused")
    private BridgeAdvancements() {
        super(null, null, null, null, null);
        throw new AssertionError("allocated, never constructed");
    }

    @Override
    public boolean award(AdvancementHolder advancement, String criterion) {
        return getOrStartProgress(advancement).grantProgress(criterion) && tell("grant", advancement, criterion);
    }

    @Override
    public boolean revoke(AdvancementHolder advancement, String criterion) {
        return getOrStartProgress(advancement).revokeProgress(criterion) && tell("revoke", advancement, criterion);
    }

    private boolean tell(String what, AdvancementHolder advancement, String criterion) {
        if (owner == null) {
            return true;
        }
        owner.bridge().toPlayer(owner, "advancement", o -> {
            o.addProperty("what", what);
            o.addProperty("id", advancement.id().toString());
            o.addProperty("criterion", criterion);
        });
        return true;
    }
}
