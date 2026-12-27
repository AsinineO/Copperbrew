package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.AbstractClientPlayer;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderLivingBase;
import net.minecraft.client.renderer.entity.RenderPlayer;
import net.minecraft.client.renderer.entity.layers.LayerRenderer;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.EntityEquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.client.event.RenderPlayerEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.Event;

/** The living things the server knows as the client has them, each its own copy, and what the mods draw on Horizon's: a hat, a backpack, wings. */
final class Mirrors {
    private Mirrors() {
    }

    private static final Map<Integer, Entity> HERE = new LinkedHashMap<>();
    /** What was last said to be drawn on each. */
    private static final Map<Integer, String> WORN = new HashMap<>();

    static void clear() {
        HERE.clear();
        WORN.clear();
    }

    /** The client's own of the server's entity, or that one. */
    static Entity of(Entity real) {
        Entity mine = HERE.get(real.getEntityId());
        return mine == null ? real : mine;
    }

    /** Before the client's tick: its world has the living things the server's has here. */
    static void follow(Minecraft minecraft, List<Entity> reals) {
        Set<Integer> gone = new HashSet<>(HERE.keySet());
        for (Entity e : reals) {
            boolean ridden = e.getPassengers().stream().anyMatch(p -> p.getUniqueID().equals(minecraft.player.getUniqueID()));
            if (!(e instanceof EntityLivingBase) && !ridden || e instanceof EntityPlayer) {
                continue;
            }
            Entity real = e;
            int id = real.getEntityId();
            Entity mine = HERE.get(id);
            if (mine == null || mine.world != minecraft.world || mine.getClass() != real.getClass()) {
                Entity made = EntityList.createEntityByIDFromName(EntityList.getKey(real), minecraft.world);
                if (made == null || made.getClass() != real.getClass()) {
                    continue;
                }
                mine = made;
                mine.setPositionAndRotation(real.posX, real.posY, real.posZ, real.rotationYaw, real.rotationPitch);
                if (mine instanceof EntityLivingBase body) {
                    body.renderYawOffset = body.prevRenderYawOffset = ((EntityLivingBase) real).renderYawOffset;
                }
                minecraft.world.addEntityToWorld(id, mine);
                HERE.put(id, mine);
            }
            gone.remove(id);
            var values = real.getDataManager().getAll();
            if (values != null) {
                mine.getDataManager().setEntryValues(values);
            }
            if (mine instanceof EntityLivingBase to && real instanceof EntityLivingBase from) {
                for (EntityEquipmentSlot slot : EntityEquipmentSlot.values()) {
                    ItemStack has = from.getItemStackFromSlot(slot);
                    if (!ItemStack.areItemStacksEqual(has, to.getItemStackFromSlot(slot))) {
                        to.setItemStackToSlot(slot, has.copy());
                    }
                }
                to.hurtTime = from.hurtTime;
                to.deathTime = from.deathTime;
            }
            if (ridden && minecraft.player.getRidingEntity() != mine) {
                minecraft.player.dismountRidingEntity();
                minecraft.player.startRiding(mine, true);
            } else if (!ridden && minecraft.player.getRidingEntity() == mine) {
                minecraft.player.dismountRidingEntity();
            }
            if (!ridden || !mine.canPassengerSteer()) { // the player's client leads what they steer
                mine.setPositionAndRotationDirect(real.posX, real.posY, real.posZ, real.rotationYaw, real.rotationPitch, 1, false);
                mine.setRotationYawHead(real.getRotationYawHead());
            }
        }
        for (int id : gone) {
            if (HERE.remove(id) == minecraft.player.getRidingEntity()) {
                minecraft.player.dismountRidingEntity();
            }
            minecraft.world.removeEntityFromWorld(id);
        }
    }

    /** After the client's tick: the server hears of the keys, what the player steers goes where their client moved it, and a vehicle may turn their view. */
    static void ridden(Minecraft minecraft, BridgePlayer real, JsonObject done) {
        var player = minecraft.player;
        Entity mine = player.getRidingEntity();
        Entity twin = real.getRidingEntity();
        boolean rides = mine != null && twin != null;
        real.moveStrafing = rides ? player.moveStrafing : 0;
        real.moveForward = rides ? player.moveForward : 0;
        real.setJumping(rides && player.movementInput.jump);
        if (!rides) {
            return;
        }
        if (mine.canPassengerSteer()) {
            twin.setPositionAndRotation(mine.posX, mine.posY, mine.posZ, mine.rotationYaw, mine.rotationPitch);
        }
        float yaw = player.rotationYaw - real.rotationYaw;
        float pitch = player.rotationPitch - real.rotationPitch;
        if (yaw != 0 || pitch != 0) {
            done.add("turn", Bridge.array(yaw, pitch));
        }
    }

    /** After the client's tick: what the mods draw on Horizon's own living things and the player, where it has changed. */
    static JsonArray worn(Minecraft minecraft, Set<Integer> horizons, int player) {
        JsonArray out = new JsonArray();
        Map<Integer, EntityLivingBase> hosts = new LinkedHashMap<>();
        HERE.forEach((id, e) -> {
            if (e instanceof EntityLivingBase living) {
                hosts.put(id, living);
            }
        });
        hosts.keySet().retainAll(horizons);
        hosts.put(minecraft.player.getEntityId(), minecraft.player);
        Map<EntityLivingBase, List<Entity>> with = new HashMap<>();
        for (Entity e : new ArrayList<>(minecraft.world.loadedEntityList)) {
            if (!e.isDead && HERE.get(e.getEntityId()) != e && !(e instanceof EntityPlayer)) {
                Entity on = host(e, minecraft);
                if (on != null) {
                    with.computeIfAbsent((EntityLivingBase) on, k -> new ArrayList<>()).add(e);
                }
            }
        }
        Set<Integer> before = new HashSet<>(WORN.keySet());
        int view = minecraft.gameSettings.thirdPersonView;
        minecraft.gameSettings.thirdPersonView = 1; // Horizon shows these when the body is seen
        try {
            for (EntityLivingBase host : hosts.values()) {
                JsonArray ops = drawn(minecraft, host, with.getOrDefault(host, List.of()));
                int id = host == minecraft.player ? player : host.getEntityId();
                if (ops.size() == 0) {
                    continue;
                }
                before.remove(id);
                String now = ops + " " + host.renderYawOffset;
                if (!now.equals(WORN.put(id, now))) {
                    out.add(said(id, host.renderYawOffset, ops));
                }
            }
        } finally {
            minecraft.gameSettings.thirdPersonView = view;
        }
        for (int id : before) {
            WORN.remove(id);
            out.add(said(id, 0, null));
        }
        return out;
    }

    private static JsonObject said(int id, float body, JsonArray ops) {
        JsonObject one = new JsonObject();
        one.addProperty("id", id);
        one.addProperty("by", Pictures.VERSION);
        one.addProperty("body", body);
        one.add("ops", ops == null ? JsonNull.INSTANCE : Faces.pack(ops));
        return one;
    }

    private static JsonArray drawn(Minecraft minecraft, EntityLivingBase host, List<Entity> with) {
        var all = minecraft.renderManager;
        all.cacheActiveRenderInfo(minecraft.world, minecraft.fontRenderer, minecraft.player, null, minecraft.gameSettings, 1);
        all.setRenderPosition(host.posX, host.posY, host.posZ);
        all.setRenderShadow(false);
        JsonArray ops = new JsonArray();
        if (!with.isEmpty()) {
            Drawing.world(() -> {
                for (Entity e : with) {
                    try {
                        all.renderEntity(e, e.posX - host.posX, e.posY - host.posY, e.posZ - host.posZ, e.rotationYaw, 1, false);
                    } catch (RuntimeException | LinkageError x) {
                        Bridge.once("drawing " + e.getClass().getName(), x);
                    }
                }
            }).forEach(ops::add);
        }
        Render<?> render = all.getEntityRenderObject(host);
        if (render instanceof RenderLivingBase<?> living) {
            @SuppressWarnings({"unchecked", "rawtypes"})
            List<LayerRenderer<?>> layers = (List) living.layerRenderers;
            List<LayerRenderer<?>> every = new ArrayList<>(layers);
            layers.removeIf(l -> l.getClass().getName().startsWith("net.minecraft."));
            try {
                if (!layers.isEmpty() || heard(host, living)) {
                    for (var op : Drawing.world(() -> all.renderEntity(host, 0, 0, 0, host.rotationYaw, 1, false))) {
                        // The body itself Horizon draws. shortcut: known by its picture being the old game's, tell them apart by when they are drawn if a mod's layer uses one
                        var sprite = op.getAsJsonObject().get("sprite");
                        if (sprite == null || !sprite.getAsString().contains("/minecraft/entity/") && !sprite.getAsString().startsWith("copperbrew_bridge:made/")) {
                            ops.add(op);
                        }
                    }
                }
            } catch (RuntimeException | LinkageError e) {
                Bridge.once("drawing what is on " + host.getClass().getName(), e);
            } finally {
                layers.clear();
                layers.addAll(every);
            }
        }
        return ops;
    }

    private static int bus = -1;

    /** Whether a mod listens for this one being drawn. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean heard(EntityLivingBase host, RenderLivingBase render) {
        try {
            if (bus < 0) {
                Field id = net.minecraftforge.fml.common.eventhandler.EventBus.class.getDeclaredField("busID");
                id.setAccessible(true);
                bus = id.getInt(MinecraftForge.EVENT_BUS);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        List<Event> drawing = new ArrayList<>(List.of(new RenderLivingEvent.Pre<>(host, render, 1, 0, 0, 0), new RenderLivingEvent.Post<>(host, render, 1, 0, 0, 0)));
        if (host instanceof AbstractClientPlayer player) {
            drawing.add(new RenderPlayerEvent.Pre(player, (RenderPlayer) (Object) render, 1, 0, 0, 0));
            drawing.add(new RenderPlayerEvent.Post(player, (RenderPlayer) (Object) render, 1, 0, 0, 0));
        }
        for (Event event : drawing) {
            if (event.getListenerList().getListeners(bus).length > 0) {
                return true;
            }
        }
        return false;
    }

    private static final Map<Class<?>, List<Field>> NAMES = new HashMap<>();

    /** Whom a thing only the client has belongs to: the living one it names, else the player. */
    private static Entity host(Entity e, Minecraft minecraft) {
        List<Field> names = NAMES.computeIfAbsent(e.getClass(), c -> {
            List<Field> found = new ArrayList<>();
            for (Class<?> k = c; k != Entity.class; k = k.getSuperclass()) {
                for (Field f : k.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && Entity.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        found.add(f);
                    }
                }
            }
            return found;
        });
        for (Field f : names) {
            try {
                if (f.get(e) instanceof EntityLivingBase on && (on == minecraft.player || HERE.get(on.getEntityId()) == on)) {
                    return on;
                }
            } catch (IllegalAccessException x) {
                throw new IllegalStateException(x);
            }
        }
        return minecraft.player;
    }
}
