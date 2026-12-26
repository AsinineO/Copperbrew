package dev.copperbrew.fabric.game;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * Immersive Portals sends a player through a portal from its renderer, which draws a second
 * world and has no place here: whoever crosses one of its portals is sent by the portal's own
 * numbers instead. Other entities go through by the mod's own code.
 */
final class ImmersivePortals {
    private ImmersivePortals() {
    }

    private static final Class<?> PORTAL = portal();
    private static final Map<UUID, Vec3> LAST_EYES = new HashMap<>();
    private static final Map<UUID, Level> LAST_LEVEL = new HashMap<>();

    private static Class<?> portal() {
        try {
            Class.forName("qouteall.imm_ptl.core.IPGlobal").getField("disableTeleportation").setBoolean(null, true); // the renderer's
            return Class.forName("qouteall.imm_ptl.core.portal.Portal");
        } catch (ReflectiveOperationException | LinkageError absent) {
            return null;
        }
    }

    private static Object ask(Object portal, String name, Object... values) throws ReflectiveOperationException {
        for (Method method : PORTAL.getMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == values.length) {
                return method.invoke(portal, values);
            }
        }
        throw new NoSuchMethodException(name);
    }

    static void tick(BridgePlayer player, ServerLevel level) {
        if (PORTAL == null) {
            return;
        }
        Vec3 eyes = player.getEyePosition();
        Vec3 before = LAST_EYES.put(player.getUUID(), eyes);
        if (LAST_LEVEL.put(player.getUUID(), level) != level || before == null || before.equals(eyes) || before.distanceTo(eyes) > 10) {
            return; // stood still, or was sent elsewhere
        }
        try {
            for (Entity portal : BridgeCreatures.all()) {
                if (PORTAL.isInstance(portal) && (Boolean) ask(portal, "canTeleportEntity", player)
                        && (Boolean) ask(portal, "isMovedThroughPortal", before, eyes)) {
                    @SuppressWarnings("unchecked")
                    ServerLevel to = level.getServer().getLevel((ResourceKey<Level>) ask(portal, "getDestDim"));
                    Vec3 feet = ((Vec3) ask(portal, "transformPoint", eyes)).subtract(0, player.getEyeHeight(), 0);
                    Vec3 look = (Vec3) ask(portal, "transformLocalVec", player.getLookAngle());
                    float yaw = (float) Math.toDegrees(Math.atan2(-look.x, look.z));
                    float pitch = (float) -Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, look.y / look.length()))));
                    player.teleportTo(to, feet.x, feet.y, feet.z, java.util.Set.of(), yaw, pitch, false);
                    LAST_LEVEL.remove(player.getUUID());
                    return;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("Copperbrew: a portal did not take the player: " + (e.getCause() == null ? e : e.getCause()));
        }
    }
}
