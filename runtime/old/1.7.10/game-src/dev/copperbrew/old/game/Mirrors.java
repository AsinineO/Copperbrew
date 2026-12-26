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
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.entity.RenderPlayer;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.client.event.RenderPlayerEvent;
import net.minecraftforge.common.MinecraftForge;
import cpw.mods.fml.common.eventhandler.Event;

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
            boolean ridden = e.riddenByEntity != null && e.riddenByEntity.getUniqueID().equals(minecraft.thePlayer.getUniqueID());
            if (!(e instanceof EntityLivingBase) && !ridden || e instanceof EntityPlayer) {
                continue;
            }
            Entity real = e;
            int id = real.getEntityId();
            Entity mine = HERE.get(id);
            if (mine == null || mine.worldObj != minecraft.theWorld || mine.getClass() != real.getClass()) {
                Entity made = EntityList.createEntityByName(EntityList.getEntityString(real), minecraft.theWorld);
                if (made == null || made.getClass() != real.getClass()) {
                    continue;
                }
                mine = made;
                mine.setPositionAndRotation(real.posX, real.posY, real.posZ, real.rotationYaw, real.rotationPitch);
                if (mine instanceof EntityLivingBase body) {
                    body.renderYawOffset = body.prevRenderYawOffset = ((EntityLivingBase) real).renderYawOffset;
                }
                minecraft.theWorld.addEntityToWorld(id, mine);
                HERE.put(id, mine);
            }
            gone.remove(id);
            mine.getDataWatcher().updateWatchedObjectsFromList(real.getDataWatcher().getAllWatched());
            if (mine instanceof EntityLivingBase to && real instanceof EntityLivingBase from) {
                for (int slot = 0; slot < 5; slot++) {
                    ItemStack has = from.getEquipmentInSlot(slot);
                    if (!ItemStack.areItemStacksEqual(has, to.getEquipmentInSlot(slot))) {
                        to.setCurrentItemOrArmor(slot, has == null ? null : has.copy());
                    }
                }
                to.hurtTime = from.hurtTime;
                to.deathTime = from.deathTime;
            }
            if (ridden && minecraft.thePlayer.ridingEntity != mine) {
                minecraft.thePlayer.mountEntity(mine);
            } else if (!ridden && minecraft.thePlayer.ridingEntity == mine) {
                minecraft.thePlayer.mountEntity(null);
            }
            mine.setPositionAndRotation2(real.posX, real.posY, real.posZ, real.rotationYaw, real.rotationPitch, 1);
            if (mine instanceof EntityLivingBase) {
                mine.setRotationYawHead(real.getRotationYawHead());
            }
        }
        for (int id : gone) {
            if (HERE.remove(id) == minecraft.thePlayer.ridingEntity) {
                minecraft.thePlayer.mountEntity(null);
            }
            minecraft.theWorld.removeEntityFromWorld(id);
        }
    }

    /** After the client's tick: the server hears of the keys, what the player steers goes where their client moved it, and a vehicle may turn their view. */
    static void ridden(Minecraft minecraft, BridgePlayer real, JsonObject done) {
        var player = minecraft.thePlayer;
        Entity mine = player.ridingEntity;
        Entity twin = real.ridingEntity;
        boolean rides = mine != null && twin != null;
        real.moveStrafing = rides ? player.moveStrafing : 0;
        real.moveForward = rides ? player.moveForward : 0;
        real.setJumping(rides && player.movementInput.jump);
        if (!rides) {
            return;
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
        hosts.put(minecraft.thePlayer.getEntityId(), minecraft.thePlayer);
        Map<EntityLivingBase, List<Entity>> with = new HashMap<>();
        for (Entity e : new ArrayList<Entity>(minecraft.theWorld.loadedEntityList)) {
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
                int id = host == minecraft.thePlayer ? player : host.getEntityId();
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
        RenderManager all = RenderManager.instance;
        all.cacheActiveRenderInfo(minecraft.theWorld, minecraft.renderEngine, minecraft.fontRendererObj, minecraft.thePlayer, null, minecraft.gameSettings, 1);
        RenderManager.renderPosX = host.posX;
        RenderManager.renderPosY = host.posY;
        RenderManager.renderPosZ = host.posZ;
        JsonArray ops = new JsonArray();
        if (!with.isEmpty()) {
            Drawing.world(() -> {
                for (Entity e : with) {
                    try {
                        all.renderEntityWithPosYaw(e, e.posX - host.posX, e.posY - host.posY + host.yOffset, e.posZ - host.posZ, e.rotationYaw, 1);
                    } catch (RuntimeException | LinkageError x) {
                        Bridge.once("drawing " + e.getClass().getName(), x);
                    }
                }
            }).forEach(ops::add);
        }
        Render render = all.getEntityRenderObject(host);
        if (render instanceof RendererLivingEntity living) {
            // What it holds Horizon draws. shortcut: hidden from the mods' layers too, tell them if one draws by it
            var held = host.getEquipmentInSlot(0);
            try {
                host.setCurrentItemOrArmor(0, null);
                if (heard(host, living)) {
                    for (var op : Drawing.world(() -> all.renderEntityWithPosYaw(host, 0, host.yOffset, 0, host.rotationYaw, 1))) {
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
                host.setCurrentItemOrArmor(0, held);
            }
        }
        return ops;
    }

    private static int bus = -1;

    /** Whether a mod listens for this one being drawn. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean heard(EntityLivingBase host, RendererLivingEntity render) {
        try {
            if (bus < 0) {
                Field id = cpw.mods.fml.common.eventhandler.EventBus.class.getDeclaredField("busID");
                id.setAccessible(true);
                bus = id.getInt(MinecraftForge.EVENT_BUS);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        List<Event> drawing = new ArrayList<>(List.of(new RenderLivingEvent.Pre(host, render, 0, 0, 0), new RenderLivingEvent.Post(host, render, 0, 0, 0)));
        if (host instanceof AbstractClientPlayer player) {
            drawing.add(new RenderPlayerEvent.Pre(player, (RenderPlayer) (Object) render, 1));
            drawing.add(new RenderPlayerEvent.Specials.Post(player, (RenderPlayer) (Object) render, 1));
            drawing.add(new RenderPlayerEvent.Specials.Pre(player, (RenderPlayer) (Object) render, 1));
            drawing.add(new RenderPlayerEvent.Post(player, (RenderPlayer) (Object) render, 1));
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
                if (f.get(e) instanceof EntityLivingBase on && (on == minecraft.thePlayer || HERE.get(on.getEntityId()) == on)) {
                    return on;
                }
            } catch (IllegalAccessException x) {
                throw new IllegalStateException(x);
            }
        }
        return minecraft.thePlayer;
    }
}
