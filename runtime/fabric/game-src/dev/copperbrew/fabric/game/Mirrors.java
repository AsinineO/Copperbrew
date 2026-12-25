package dev.copperbrew.fabric.game;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;

/**
 * The mods' creatures as the player's side has them. On Java a client keeps a creature of its own for each of the
 * server's, told only what the server syncs, and that one is drawn: its animations, trailing tails and particles are the
 * work of code that runs on no other side. So each twin ({@link BridgeCreatures}) has a mirror here, in the client's
 * world, which follows it and ticks after it.
 */
final class Mirrors {
    private static final Map<UUID, Entity> MIRRORS = new HashMap<>();
    /** The kinds whose client side needs more than the bridge has: drawn from the server's creature. */
    private static final Set<EntityType<?>> WITHOUT = new HashSet<>();

    private Mirrors() {
    }

    /** The mirror after a tick that followed the twin's, or the twin itself where it has none. */
    static Entity tick(Entity twin) {
        // shortcut: living ones only; what else mods add (a contraption) needs its spawn packet's own data, send it when one is seen to
        if (!(twin instanceof LivingEntity server) || WITHOUT.contains(twin.getType()) || net.minecraft.client.Minecraft.getInstance().level == null) {
            return twin;
        }
        try {
            LivingEntity mirror = (LivingEntity) MIRRORS.get(twin.getUUID());
            if (mirror == null) {
                mirror = (LivingEntity) twin.getType().create(net.minecraft.client.Minecraft.getInstance().level, EntitySpawnReason.LOAD);
                mirror.setUUID(twin.getUUID());
                mirror.setId(twin.getId());
                mirror.snapTo(twin.getX(), twin.getY(), twin.getZ(), twin.getYRot(), twin.getXRot());
                mirror.yBodyRot = server.yBodyRot;
                mirror.noPhysics = true; // the server's one meets the world: this one goes where that one went
                synced(mirror, twin.getEntityData().getNonDefaultValues());
                MIRRORS.put(twin.getUUID(), mirror);
            } else {
                synced(mirror, twin.getEntityData().packDirty());
            }
            for (EquipmentSlot slot : EquipmentSlot.values()) {
                ItemStack worn = server.getItemBySlot(slot);
                if (!ItemStack.matches(worn, mirror.getItemBySlot(slot))) {
                    mirror.setItemSlot(slot, worn.copy());
                }
            }
            Entity carrier = twin.getVehicle() == null ? null : MIRRORS.get(twin.getVehicle().getUUID());
            if (carrier == null) {
                mirror.stopRiding();
            } else if (mirror.getVehicle() != carrier) {
                mirror.startRiding(carrier, true, false);
            }
            mirror.setOldPosAndRot();
            mirror.tickCount++;
            follow(mirror, server);
            mirror.tick();
            follow(mirror, server);
            return mirror;
        } catch (RuntimeException | LinkageError e) {
            WITHOUT.add(twin.getType());
            MIRRORS.remove(twin.getUUID());
            System.err.println("Copperbrew: " + twin.getType() + " has no client side of its own: " + e);
            StackTraceElement[] trace = e.getStackTrace();
            for (int i = 0; i < Math.min(8, trace.length); i++) {
                System.err.println("    at " + trace[i]);
            }
            return twin;
        }
    }

    private static void synced(Entity mirror, List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> values) {
        if (values != null) {
            mirror.getEntityData().assignValues(values);
        }
    }

    /** What packets tell a client of a creature's movement, swings and hurts. */
    private static void follow(LivingEntity mirror, LivingEntity server) {
        mirror.setPos(server.getX(), server.getY(), server.getZ());
        mirror.setYRot(server.getYRot());
        mirror.setXRot(server.getXRot());
        mirror.setYHeadRot(server.getYHeadRot());
        mirror.setDeltaMovement(server.getDeltaMovement());
        mirror.setOnGround(server.onGround());
        mirror.hurtTime = server.hurtTime;
        mirror.hurtDuration = server.hurtDuration;
        mirror.deathTime = server.deathTime;
        if (server.isSwinging() && !mirror.isSwinging()) {
            mirror.swing(net.minecraft.world.InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
        }
    }

    /** The mirror with this number, which is its twin's, or null. */
    static Entity byId(int id) {
        for (Entity mirror : MIRRORS.values()) {
            if (mirror.getId() == id) {
                return mirror;
            }
        }
        return null;
    }

    /** An event the server tells its clients of ({@code Level.broadcastEntityEvent}). */
    static void event(Entity twin, byte event) {
        Entity mirror = MIRRORS.get(twin.getUUID());
        if (mirror != null) {
            mirror.handleEntityEvent(event);
        }
    }

    static void gone(UUID twin) {
        MIRRORS.remove(twin);
    }
}
