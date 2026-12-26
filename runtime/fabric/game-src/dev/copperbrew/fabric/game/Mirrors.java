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

    /** The local player's server side where it rides the twin, else null. */
    static Entity rider(Entity twin) {
        var me = net.minecraft.client.Minecraft.getInstance().player;
        if (me != null) {
            for (Entity rider : twin.getPassengers()) {
                if (rider.getUUID().equals(me.getUUID())) {
                    return rider;
                }
            }
        }
        return null;
    }

    /**
     * The mirror after a tick that followed the twin's, or the twin itself where it has none. The one the player steers
     * goes first, as on Java: the client moves it by the player's keys, and the server's one goes where it went.
     */
    static Entity tick(Entity twin) {
        var me = net.minecraft.client.Minecraft.getInstance().player;
        Entity rider = rider(twin);
        // shortcut: living and ridden ones only; what else mods add (a contraption) needs its spawn packet's own data, send it when one is seen to
        if (rider == null && !(twin instanceof LivingEntity)) {
            gone(twin.getUUID());
            return twin;
        }
        if (WITHOUT.contains(twin.getType()) || net.minecraft.client.Minecraft.getInstance().level == null) {
            return twin;
        }
        try {
            Entity mirror = MIRRORS.get(twin.getUUID());
            if (mirror == null) {
                mirror = twin.getType().create(net.minecraft.client.Minecraft.getInstance().level, EntitySpawnReason.LOAD);
                mirror.setUUID(twin.getUUID());
                mirror.setId(twin.getId());
                mirror.snapTo(twin.getX(), twin.getY(), twin.getZ(), twin.getYRot(), twin.getXRot());
                if (twin instanceof LivingEntity server) {
                    ((LivingEntity) mirror).yBodyRot = server.yBodyRot;
                }
                mirror.noPhysics = true; // the server's one meets the world: this one goes where that one went
                synced(mirror, twin.getEntityData().getNonDefaultValues());
                MIRRORS.put(twin.getUUID(), mirror);
            } else {
                synced(mirror, twin.getEntityData().packDirty());
            }
            if (twin instanceof LivingEntity server) {
                for (EquipmentSlot slot : EquipmentSlot.values()) {
                    ItemStack worn = server.getItemBySlot(slot);
                    if (!ItemStack.matches(worn, ((LivingEntity) mirror).getItemBySlot(slot))) {
                        ((LivingEntity) mirror).setItemSlot(slot, worn.copy());
                    }
                }
            }
            Entity carrier = twin.getVehicle() == null ? null : MIRRORS.get(twin.getVehicle().getUUID());
            if (carrier == null) {
                mirror.stopRiding();
            } else if (mirror.getVehicle() != carrier) {
                mirror.startRiding(carrier, true, false);
            }
            boolean steered = false;
            if (rider != null) {
                me.setYRot(rider.getYRot());
                me.setXRot(rider.getXRot());
                if (me.getVehicle() != mirror) {
                    me.removeVehicle();
                    me.startRiding(mirror, true, false);
                }
                keys(me, (net.minecraft.server.level.ServerPlayer) rider, mirror, twin);
                steered = mirror.getControllingPassenger() == me;
                mirror.noPhysics = !steered && mirror.noPhysics;
            } else if (me != null && me.getVehicle() == mirror) {
                me.removeVehicle();
                mirror.noPhysics = true;
            }
            mirror.setOldPosAndRot();
            mirror.tickCount++;
            if (!steered) {
                follow(mirror, twin);
            }
            mirror.tick();
            if (steered) {
                twin.setPos(mirror.getX(), mirror.getY(), mirror.getZ());
                twin.setYRot(mirror.getYRot());
                twin.setXRot(mirror.getXRot());
                twin.setYHeadRot(mirror.getYHeadRot());
                twin.setOnGround(mirror.onGround());
            } else {
                follow(mirror, twin);
            }
            if (rider != null && Bridge.DEBUG_USE && mirror.tickCount % 20 == 0) {
                System.err.println("Copperbrew: riding " + mirror + " steered " + steered + " by " + mirror.getControllingPassenger() + ", twin's " + twin.getControllingPassenger()
                        + ", moving " + mirror.getDeltaMovement() + ", keys " + BridgeKeys.held + " " + me.xxa + " " + me.zza + " " + me.input.keyPresses + ", synced "
                        + mirror.getEntityData().getNonDefaultValues() + ", its server's " + twin.getEntityData().getNonDefaultValues());
            }
            if (rider != null) {
                me.setOldPosAndRot();
                mirror.positionRider(me); // which may turn the player with it
                turn[0] += me.getYRot() - rider.getYRot();
                turn[1] += me.getXRot() - rider.getXRot();
            }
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

    /** How far vehicles turned the player's view (yaw, pitch) since it was last told. */
    static final float[] turn = new float[2];
    private static int jump;

    /** The player's keys on what they ride, as {@code LocalPlayer.aiStep} has them: a creature's jump is the stronger the longer the key was held. */
    private static void keys(net.minecraft.client.player.LocalPlayer me, net.minecraft.server.level.ServerPlayer rider, Entity mirror, Entity twin) {
        if (!(me.input instanceof net.minecraft.client.player.KeyboardInput)) {
            me.input = new net.minecraft.client.player.KeyboardInput(net.minecraft.client.Minecraft.getInstance().options);
        }
        me.input.tick();
        var go = me.input.getMoveVector();
        me.xxa = go.x * 0.98f;
        me.zza = go.y * 0.98f;
        boolean jumps = me.input.keyPresses.jump();
        me.setJumping(jumps);
        if (mirror instanceof net.minecraft.world.entity.vehicle.boat.AbstractBoat boat) {
            var pressed = me.input.keyPresses;
            boat.setInput(pressed.left(), pressed.right(), pressed.forward(), pressed.backward());
        }
        // The server hears of the keys too: much steers by its own player's.
        rider.setLastClientInput(me.input.keyPresses);
        rider.xxa = me.xxa;
        rider.zza = me.zza;
        rider.setJumping(jumps);
        if (jumps) {
            jump++;
        } else if (jump > 0) {
            int power = (int) (jump <= 10 ? (jump - 1) * 10 : 80 + 20f / (jump - 10));
            jump = 0;
            if (mirror instanceof net.minecraft.world.entity.PlayerRideableJumping jumper && jumper.canJump()) {
                jumper.onPlayerJump(power);
                ((net.minecraft.world.entity.PlayerRideableJumping) twin).handleStartJump(power);
            }
        }
    }

    private static void synced(Entity mirror, List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> values) {
        if (values != null) {
            mirror.getEntityData().assignValues(values);
        }
    }

    /** What packets tell a client of a creature's movement, swings and hurts. */
    private static void follow(Entity mirror, Entity server) {
        mirror.setPos(server.getX(), server.getY(), server.getZ());
        mirror.setYRot(server.getYRot());
        mirror.setXRot(server.getXRot());
        mirror.setYHeadRot(server.getYHeadRot());
        mirror.setDeltaMovement(server.getDeltaMovement());
        mirror.setOnGround(server.onGround());
        if (server instanceof LivingEntity living) {
            follow((LivingEntity) mirror, living);
        }
    }

    private static void follow(LivingEntity mirror, LivingEntity server) {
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
        Entity mirror = MIRRORS.remove(twin);
        var me = net.minecraft.client.Minecraft.getInstance().player;
        if (mirror != null && me != null && me.getVehicle() == mirror) {
            me.removeVehicle();
        }
    }
}
