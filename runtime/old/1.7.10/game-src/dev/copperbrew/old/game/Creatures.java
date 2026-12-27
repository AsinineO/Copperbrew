package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.SharedMonsterAttributes;
import net.minecraft.entity.EntityLiving;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;

/** The mods' creatures: each is a real one that thinks and moves by its own code, and a body in Horizon's world ({@code BridgeCreatures} of the newer games). */
final class Creatures {
    private Creatures() {
    }

    private static final Map<UUID, Entity> TWINS = new LinkedHashMap<>();
    private static final Map<UUID, Integer> BODIES = new LinkedHashMap<>();

    /** The entity's name in Horizon: {@code BuildCraft|Core.robot} is {@code buildcraft_core:robot}. */
    static String id(String kind) {
        int dot = kind.indexOf('.');
        String id = dot < 0 ? Export.namespace() + ":" + Names.safe(kind) : Names.safe(kind.substring(0, dot)).replace('/', '_') + ":" + Names.safe(kind.substring(dot + 1));
        KINDS.put(id, kind);
        return id;
    }

    /** This game's names of the mods' entities, by Horizon's. */
    private static final Map<String, String> KINDS = new LinkedHashMap<>();

    static {
        EntityList.stringToClassMapping.keySet().forEach(kind -> id((String) kind));
    }

    static JsonArray describe(Export export) {
        JsonArray out = new JsonArray();
        BridgeWorld world = BridgeServer.world(0);
        for (Object named : EntityList.stringToClassMapping.keySet()) {
            String type = (String) named;
            Class<?> made = (Class<?>) EntityList.stringToClassMapping.get(type);
            if (made.getName().startsWith("net.minecraft.") || java.lang.reflect.Modifier.isAbstract(made.getModifiers())) {
                continue;
            }
            try {
                Entity one = EntityList.createEntityByName(type, world);
                JsonObject d = new JsonObject();
                d.addProperty("id", id(type));
                String kind = "misc";
                for (net.minecraft.entity.EnumCreatureType is : net.minecraft.entity.EnumCreatureType.values()) {
                    if (kind.equals("misc") && one instanceof EntityLivingBase && one.isCreatureType(is, false)) {
                        kind = is == net.minecraft.entity.EnumCreatureType.waterCreature ? "water_creature" : is == net.minecraft.entity.EnumCreatureType.monster ? "monster" : is.name().toLowerCase(java.util.Locale.ROOT);
                    }
                }
                d.addProperty("category", kind);
                d.addProperty("width", one.width);
                d.addProperty("height", one.height);
                d.addProperty("fire_immune", one.isImmuneToFire);
                d.addProperty("summonable", true);
                d.addProperty("living", one instanceof EntityLivingBase);
                if (one instanceof EntityLivingBase living) {
                    JsonObject values = new JsonObject();
                    for (Object[] is : new Object[][] {{"max_health", SharedMonsterAttributes.maxHealth}, {"movement_speed", SharedMonsterAttributes.movementSpeed},
                        {"attack_damage", SharedMonsterAttributes.attackDamage}, {"knockback_resistance", SharedMonsterAttributes.knockbackResistance},
                        {"follow_range", SharedMonsterAttributes.followRange}}) {
                        var has = living.getEntityAttribute((net.minecraft.entity.ai.attributes.IAttribute) is[1]);
                        if (has != null) {
                            values.addProperty("minecraft:" + is[0], has.getBaseValue());
                        }
                    }
                    d.add("attributes", values);
                }
                d.add("seats", seats(one, world));
                out.add(d);
                export.name("entity." + d.get("id").getAsString().replace(':', '.').replace('/', '.'), one.getCommandSenderName(), "entity." + type + ".name");
            } catch (RuntimeException | LinkageError e) {
                export.warn("creature " + type + " left out", e);
            }
        }
        return out;
    }

    /** Where riders sit, from its feet as it faces south: its own code places test riders. A player sits a little lower than those, and Horizon's a little lower than what it is told. */
    private static JsonArray seats(Entity one, BridgeWorld world) {
        JsonArray out = new JsonArray();
        try {
            one.setLocationAndAngles(0, 0, 0, 0, 0);
            Entity rider = new net.minecraft.entity.passive.EntityPig(world);
            rider.mountEntity(one);
            one.updateRiderPosition();
            out.add(Bridge.array(rider.posX, rider.posY + 0.1, rider.posZ));
        } catch (RuntimeException | LinkageError needsMore) {
            // Horizon's own: the top of its box.
        }
        return out;
    }

    static void clear() {
        TWINS.clear();
        BODIES.clear();
    }

    static List<Entity> all(BridgeWorld world) {
        List<Entity> out = new ArrayList<>(TWINS.values());
        out.removeIf(e -> e.worldObj != world);
        return out;
    }

    /** The creature whose body in Horizon has this number, or null. */
    static Entity twin(int body) {
        return BODIES.entrySet().stream().filter(e -> e.getValue() == body).map(e -> TWINS.get(e.getKey())).findFirst().orElse(null);
    }

    private static String save(Entity twin) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            NBTTagCompound saved = new NBTTagCompound();
            twin.writeToNBT(saved);
            CompressedStreamTools.write(saved, new DataOutputStream(bytes));
            return Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (IOException | RuntimeException e) {
            Bridge.problem(e);
            return null;
        }
    }

    /** Its save, as the part of its body's data where Rust keeps it: it may unload before its first tick. */
    static NBTTagCompound kept(Entity twin) {
        NBTTagCompound kept = new NBTTagCompound();
        String saved = save(twin);
        if (saved != null) {
            NBTTagCompound one = new NBTTagCompound();
            one.setString("nbt", saved);
            NBTTagCompound ours = new NBTTagCompound();
            ours.setTag("twin", one);
            kept.setTag("copperbrew", ours);
        }
        return kept;
    }

    static void adopt(Entity entity) {
        TWINS.put(entity.getUniqueID(), entity);
    }

    static void tick(BridgeWorld world, JsonObject request, JsonObject done) {
        for (JsonElement g : list(request, "gone")) {
            UUID uuid = UUID.fromString(g.getAsString());
            TWINS.remove(uuid);
            BODIES.remove(uuid);
        }
        List<Entity> ticking = new ArrayList<>();
        Lights.BOXES.learn(request);
        for (JsonElement e : list(request, "creatures")) {
            JsonObject c = e.getAsJsonObject();
            UUID uuid = UUID.fromString(c.get("uuid").getAsString());
            Entity twin = TWINS.get(uuid);
            if (twin == null) {
                twin = made(world, c, uuid);
                if (twin == null) {
                    continue;
                }
                TWINS.put(uuid, twin);
            }
            BODIES.put(uuid, c.get("id").getAsInt());
            ticking.add(twin);
        }
        // Who got on or off a body by Horizon's own doing (sneaking off, a command).
        for (JsonElement e : list(request, "rides")) {
            JsonObject ride = e.getAsJsonObject();
            int id = ride.get("rider").getAsInt();
            Entity vehicle = twin(ride.get("vehicle").getAsInt());
            Entity rider = twin(id);
            for (Object p : world.playerEntities) {
                rider = p instanceof BridgePlayer player && player.horizon == id ? player : rider;
            }
            if (rider == null || vehicle == null) {
                continue;
            }
            try {
                if (ride.get("what").getAsString().equals("on")) {
                    rider.mountEntity(vehicle);
                } else if (rider.ridingEntity == vehicle) {
                    rider.mountEntity(null);
                }
            } catch (RuntimeException | LinkageError ex) {
                Bridge.problem(ex);
            }
        }
        for (JsonElement h : list(request, "hurts")) {
            JsonObject hit = h.getAsJsonObject();
            Entity twin = TWINS.get(UUID.fromString(hit.get("uuid").getAsString()));
            if (twin != null && !dying(twin)) {
                Entity attacker = hit.has("attacker") && !hit.get("attacker").isJsonNull() ? world.find(UUID.fromString(hit.get("attacker").getAsString())) : null;
                try {
                    if (hit.get("type").getAsString().equals("minecraft:generic_kill")) { // the command
                        if (!twin.attackEntityFrom(Names.damage("minecraft:generic_kill", null), Float.MAX_VALUE)) {
                            twin.setDead();
                        }
                        continue;
                    }
                    twin.attackEntityFrom(Names.damage(hit.get("type").getAsString(), attacker), hit.get("amount").getAsFloat());
                } catch (RuntimeException | LinkageError ex) {
                    Bridge.problem(ex);
                }
            }
        }
        JsonArray out = new JsonArray();
        for (Entity twin : ticking) {
            out.add(ticked(world, twin));
        }
        done.add("creatures", out);
    }

    private static JsonArray list(JsonObject request, String name) {
        return request.get(name) instanceof JsonArray list ? list : new JsonArray();
    }

    private static Entity made(BridgeWorld world, JsonObject c, UUID uuid) {
        Entity twin = EntityList.createEntityByName(KINDS.get(c.get("type").getAsString()), world);
        if (twin == null) {
            Bridge.note("creature " + c.get("type").getAsString() + " could not be made");
            return null;
        }
        boolean fresh = c.get("fresh").getAsBoolean();
        if (c.has("saved") && !fresh) {
            try {
                twin.readFromNBT(CompressedStreamTools.read(new DataInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(c.get("saved").getAsString())))));
            } catch (IOException | RuntimeException e) {
                Bridge.problem(e);
            }
        }
        twin.entityUniqueID = uuid;
        twin.setEntityId(c.get("id").getAsInt());
        JsonArray at = c.getAsJsonArray("pos");
        JsonArray look = c.getAsJsonArray("rot");
        twin.setLocationAndAngles(at.get(0).getAsDouble(), at.get(1).getAsDouble(), at.get(2).getAsDouble(), look.get(0).getAsFloat(), look.get(1).getAsFloat());
        if (fresh && twin instanceof EntityLiving) {
            try {
                ((EntityLiving) twin).onSpawnWithEgg(null);
            } catch (RuntimeException | LinkageError e) {
                Bridge.problem(e);
            }
        }
        return twin;
    }

    private static JsonObject ticked(BridgeWorld world, Entity twin) {
        if (!twin.isDead) {
            try {
                twin.lastTickPosX = twin.posX;
                twin.lastTickPosY = twin.posY;
                twin.lastTickPosZ = twin.posZ;
                twin.prevRotationYaw = twin.rotationYaw;
                twin.prevRotationPitch = twin.rotationPitch;
                twin.ticksExisted++;
                if (twin.isRiding()) {
                    twin.updateRidden();
                } else {
                    twin.onUpdate();
                }
            } catch (RuntimeException | LinkageError e) {
                Bridge.once("the tick of " + twin.getClass().getName(), e);
            }
        }
        JsonObject r = new JsonObject();
        r.addProperty("id", BODIES.get(twin.getUniqueID()));
        if (twin.riddenByEntity != null) {
            JsonArray riders = new JsonArray();
            riders.add(new com.google.gson.JsonPrimitive(twin.riddenByEntity instanceof BridgePlayer player ? player.horizon : twin.riddenByEntity.getEntityId()));
            r.add("riders", riders);
        }
        r.add("pos", Bridge.array(twin.posX, twin.posY, twin.posZ));
        r.addProperty("yaw", twin.rotationYaw);
        r.addProperty("pitch", twin.rotationPitch);
        r.addProperty("head", twin instanceof EntityLivingBase ? twin.getRotationYawHead() : twin.rotationYaw);
        if (twin instanceof EntityLivingBase living) {
            r.addProperty("health", living.getHealth());
        }
        if (dying(twin)) {
            r.addProperty("dead", true);
        } else if (twin.isDead) {
            r.addProperty("gone", true);
        } else {
            JsonArray draw = Pace.due(twin, world.playerEntities) ? Client.drawn(twin) : null;
            if (draw != null) {
                r.add("draw", draw);
            }
            if ((twin.ticksExisted + twin.getEntityId()) % 100 == 0) {
                String saved = save(twin);
                if (saved != null) {
                    r.addProperty("saved", saved);
                }
            }
        }
        if (twin.isDead || dying(twin)) {
            TWINS.remove(twin.getUniqueID());
            BODIES.remove(twin.getUniqueID());
        }
        return r;
    }

    private static boolean dying(Entity twin) {
        return twin instanceof EntityLivingBase living && living.getHealth() <= 0;
    }
}
