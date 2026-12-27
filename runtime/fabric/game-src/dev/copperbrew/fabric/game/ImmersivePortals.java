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

    /** Those near the player, for drawing them as windows (Rust's {@code see_through}); null without the mod. */
    static com.google.gson.JsonArray near(net.minecraft.world.entity.player.Player player) {
        if (PORTAL == null) {
            return null;
        }
        var found = new com.google.gson.JsonArray();
        for (Entity portal : BridgeCreatures.all()) {
            if (!PORTAL.isInstance(portal) || portal.distanceToSqr(player) > 96 * 96 || !whole(portal)) {
                continue;
            }
            try {
                if (!(Boolean) ask(portal, "isVisible")) {
                    continue;
                }
                var one = new com.google.gson.JsonObject();
                Vec3 at = (Vec3) ask(portal, "getOriginPos");
                one.add("at", list(at));
                one.add("right", list(((Vec3) ask(portal, "getAxisW")).scale((Double) ask(portal, "getWidth") / 2)));
                one.add("up", list(((Vec3) ask(portal, "getAxisH")).scale((Double) ask(portal, "getHeight") / 2)));
                one.add("to", list((Vec3) ask(portal, "transformPoint", at)));
                one.add("turn", turn(portal));
                one.addProperty("dim", ((ResourceKey<?>) ask(portal, "getDestDim")).identifier().toString());
                found.add(one);
            } catch (ReflectiveOperationException | RuntimeException e) {
                System.err.println("Copperbrew: a portal is not drawn: " + (e.getCause() == null ? e : e.getCause()));
            }
        }
        return found;
    }

    /** Where the three axes point on the far side. */
    private static com.google.gson.JsonArray turn(Object portal) throws ReflectiveOperationException {
        var turn = new com.google.gson.JsonArray();
        turn.add(list((Vec3) ask(portal, "transformLocalVec", new Vec3(1, 0, 0))));
        turn.add(list((Vec3) ask(portal, "transformLocalVec", new Vec3(0, 1, 0))));
        turn.add(list((Vec3) ask(portal, "transformLocalVec", new Vec3(0, 0, 1))));
        return turn;
    }

    /** Whether it knows which way it faces: one just made does not yet. */
    private static boolean whole(Object portal) {
        try {
            return ask(portal, "getAxisW") != null && ask(portal, "getAxisH") != null;
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    private static com.google.gson.JsonArray list(Vec3 v) {
        var list = new com.google.gson.JsonArray();
        list.add(v.x);
        list.add(v.y);
        list.add(v.z);
        return list;
    }

    /** A portal whose far side is still loading: what to do with it once it is. One level stands for whichever dimension is ticked, so {@code dim} says which. */
    private record Lit(ResourceKey<Level> dim, ServerLevel from, ServerLevel to, net.minecraft.core.BlockPos there, Object rules, Object form, Object frame) {
    }

    private static final java.util.List<Lit> LOADING = new java.util.ArrayList<>();
    /** Fires whose own chunk is still loading. */
    private static final java.util.Set<net.minecraft.core.GlobalPos> FIRES = new java.util.LinkedHashSet<>();

    /**
     * Fires lit in obsidian frames at {@code fires}: the mod's own rules find the frame, the place
     * and frame on the other side, and make the portals. Only its waiting for the far side's chunks
     * is done here, as the mod's works with Minecraft's chunk tickets.
     * shortcut: looks for an existing frame in the 9 chunks around the place (the mod: 128 blocks), widen when players miss it.
     */
    static void lit(ServerLevel level, com.google.gson.JsonArray fires) {
        if (PORTAL == null || fires == null) {
            return;
        }
        String mod = "qouteall.imm_ptl.";
        try {
            for (var fire : fires) {
                var pos = Bridge.pos(fire.getAsJsonArray());
                FIRES.add(net.minecraft.core.GlobalPos.of(level.dimension(), pos));
                for (int i = 0; i < 9; i++) { // the frame may be as new as the fire
                    ((BridgeChunk) level.getChunk((pos.getX() >> 4) + i % 3 - 1, (pos.getZ() >> 4) + i / 3 - 1)).forgetAll();
                }
            }
            for (var fire : java.util.List.copyOf(FIRES)) {
                var pos = fire.pos();
                if (fire.dimension() != level.dimension() || !loaded(level, pos)) {
                    continue;
                }
                FIRES.remove(fire);
                Object rules = Class.forName(mod + "peripheral.portal_generation.IntrinsicPortalGeneration")
                        .getField(level.dimension() == Level.NETHER ? "intrinsicFromNether" : "intrinsicToNether").get(null);
                Object form = rules.getClass().getField("form").get(rules);
                Object frame = callIn(Class.forName(mod + "core.portal.nether_portal.NetherPortalGeneration"), null, "findFrameShape",
                        level, pos, call(form, "getAreaPredicate"), call(form, "getThisSideFramePredicate"));
                System.err.println("Copperbrew: a fire lit at " + pos + (frame == null ? " has no frame for a portal" : " makes a portal"));
                if (frame == null) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                ServerLevel to = level.getServer().getLevel((ResourceKey<Level>) rules.getClass().getField("toDimension").get(rules));
                Object box = frame.getClass().getField("innerAreaBox").get(frame);
                LOADING.add(new Lit(level.dimension(), level, to, (net.minecraft.core.BlockPos) call(rules, "mapPosition", call(box, "getCenter"), level, to),
                        rules, form, frame));
            }
            for (Lit one : java.util.List.copyOf(LOADING)) {
                if (one.dim != level.dimension()) {
                    continue;
                }
                Bridge bridge = ((BridgeLevel) level).bridge();
                bridge.runsAgain = true;
                try {
                    if (make(one)) {
                        LOADING.remove(one);
                    }
                } finally {
                    bridge.runsAgain = false;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            LOADING.clear();
            FIRES.clear();
            Throwable why = e instanceof java.lang.reflect.InvocationTargetException ? e.getCause() : e;
            System.err.println("Copperbrew: a lit portal was not made: " + why + java.util.Arrays.stream(why.getStackTrace()).limit(8).toList());
        }
    }

    /** Makes the portals of {@code one}; false while the far side's chunks load. */
    private static boolean make(Lit one) throws ReflectiveOperationException {
        String mod = "qouteall.imm_ptl.core.portal.nether_portal.";
        try {
            if (!loaded(one.to, one.there)) {
                return false;
            }
            Object blocks = callIn(Class.forName(mod + "FastBlockAccess"), null, "from",
                    one.to, new net.minecraft.world.level.ChunkPos(one.there.getX() >> 4, one.there.getZ() >> 4), 1);
            Object made = callIn(Class.forName(mod + "FrameSearching"), null, "searchPortalFrame",
                    blocks, 1, one.there, call(one.form, "getOtherSideFramePredicate"),
                    call(one.form, "getFrameMatchingFunc", one.from, one.to, one.frame));
            if (made == null) {
                made = call(one.form, "getNewPortalPlacement", one.to, one.there, one.from, one.frame, null);
                if (made == null) {
                    return true;
                }
                call(one.form, "generateNewFrame", one.from, one.frame, one.to, made.getClass().getField("toShape").get(made));
            }
            call(one.rules, "onPortalsGenerated", call(one.form, "generatePortalEntitiesAndPlaceholder", made));
            return true;
        } catch (Bridge.ChunkNotLoaded e) {
            return false;
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof Bridge.ChunkNotLoaded) {
                return false;
            }
            throw e;
        }
    }

    /** Whether the 9 chunks around {@code at} can be read; asking loads them. */
    private static boolean loaded(ServerLevel level, net.minecraft.core.BlockPos at) {
        boolean all = true;
        for (int i = 0; i < 9; i++) {
            var chunk = (BridgeChunk) level.getChunk((at.getX() >> 4) + i % 3 - 1, (at.getZ() >> 4) + i / 3 - 1);
            if (Bridge.missing(chunk.getSections()[0])) {
                chunk.forgetAll(); // so it is asked for again
                all = false;
            }
        }
        return all;
    }

    private static Object call(Object on, String name, Object... values) throws ReflectiveOperationException {
        return callIn(on.getClass(), on, name, values);
    }

    /** The method of that name which takes these values. */
    private static Object callIn(Class<?> type, Object on, String name, Object... values) throws ReflectiveOperationException {
        for (Method method : type.getMethods()) {
            boolean fits = method.getName().equals(name) && method.getParameterCount() == values.length;
            for (int i = 0; fits && i < values.length; i++) {
                Class<?> wants = method.getParameterTypes()[i];
                fits = values[i] == null ? !wants.isPrimitive() : wants == int.class ? values[i] instanceof Integer : wants.isInstance(values[i]);
            }
            if (fits) {
                return method.invoke(on, values);
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name);
    }

    static void tick(BridgePlayer player, ServerLevel level) {
        if (PORTAL == null) {
            return;
        }
        Vec3 eyes = player.getEyePosition();
        Vec3 before = LAST_EYES.put(player.getUUID(), eyes);
        if (LAST_LEVEL.put(player.getUUID(), level) != level || before == null || before.equals(eyes) || before.distanceTo(eyes) > 4) {
            return; // stood still, or was sent elsewhere
        }
        try {
            for (Entity portal : BridgeCreatures.all()) {
                if (PORTAL.isInstance(portal) && whole(portal) && (Boolean) ask(portal, "canTeleportEntity", player)
                        && (Boolean) ask(portal, "isMovedThroughPortal", before, eyes)) {
                    @SuppressWarnings("unchecked")
                    ServerLevel to = level.getServer().getLevel((ResourceKey<Level>) ask(portal, "getDestDim"));
                    Vec3 feet = ((Vec3) ask(portal, "transformPoint", eyes)).subtract(0, player.getEyeHeight(), 0);
                    Vec3 look = (Vec3) ask(portal, "transformLocalVec", player.getLookAngle());
                    float yaw = (float) Math.toDegrees(Math.atan2(-look.x, look.z));
                    float pitch = (float) -Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, look.y / look.length()))));
                    player.through = new com.google.gson.JsonObject();
                    player.through.add("eyes", list(eyes));
                    player.through.add("way", list(eyes.subtract(before)));
                    player.through.add("turn", turn(portal));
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
