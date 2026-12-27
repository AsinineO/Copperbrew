package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagByte;
import net.minecraft.nbt.NBTTagByteArray;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagDouble;
import net.minecraft.nbt.NBTTagFloat;
import net.minecraft.nbt.NBTTagInt;
import net.minecraft.nbt.NBTTagIntArray;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagLong;
import net.minecraft.nbt.NBTTagLongArray;
import net.minecraft.nbt.NBTTagShort;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.util.ResourceLocation;

/** Horizon's own entities near the players as the mods see them, and what the mods do to them ({@code BridgeNeighbours} of the newer games). */
final class Neighbours {
    private Neighbours() {
    }

    private static final Map<Integer, Entity> HERE = new LinkedHashMap<>();
    /** Every one seen before, still the same: mods keep what they know of a creature by it. */
    private static final Map<Integer, Entity> KNOWN = new LinkedHashMap<>();
    private static final Map<Integer, NBTTagCompound> LOADED = new LinkedHashMap<>();
    /** This game's kinds of vanilla entity, by 26.3's names. */
    private static final Map<String, ResourceLocation> KINDS = new LinkedHashMap<>();

    static {
        for (ResourceLocation id : EntityList.getEntityNameList()) {
            if (Names.vanilla(id) && !id.equals(EntityList.PLAYER) && !id.equals(EntityList.LIGHTNING_BOLT)) {
                NBTTagCompound old = new NBTTagCompound();
                old.setString("id", id.toString());
                KINDS.putIfAbsent(Names.later("ENTITY", old).getString("id"), id);
            }
        }
    }

    static List<Entity> all() {
        return new ArrayList<>(HERE.values());
    }

    /** Those of a world, between Horizon's calls too: a message from the client may ask of one then. */
    /**
     * The items this request dropped, and what Horizon is told of each: mods break a block and pick up what
     * fell in one go, so until the request ends they are in the world here too.
     */
    private static final java.util.Map<EntityItem, JsonObject> BORN = new java.util.IdentityHashMap<>();

    private static void item(JsonObject m, EntityItem item) {
            NBTTagCompound nbt = new NBTTagCompound();
            nbt.setTag("Item", Names.write(item.getItem()));
            nbt.setShort("PickupDelay", (short) item.pickupDelay);
            nbt.setTag("Motion", list(item.motionX, item.motionY, item.motionZ));
            m.addProperty("nbt", nbt.toString());
        m.add("at", Bridge.array(item.posX, item.posY, item.posZ));
    }

    /** What Horizon is told at a request's end: the items dropped as they are now, but for those taken again. */
    static JsonArray settled(JsonArray told) {
        java.util.Map<JsonElement, EntityItem> items = new java.util.IdentityHashMap<>();
        BORN.forEach((item, m) -> items.put(m, item));
        JsonArray out = new JsonArray();
        for (JsonElement m : told) {
            EntityItem item = items.get(m);
            if (item != null) {
                BORN.remove(item);
                if (item.isDead || item.getItem().isEmpty()) {
                    continue;
                }
                item((JsonObject) m, item);
            }
            out.add(m);
        }
        return out;
    }

    static List<Entity> known(BridgeWorld world) {
        List<Entity> out = new ArrayList<>(KNOWN.values());
        out.addAll(BORN.keySet());
        out.removeIf(e -> e.world != world || e.isDead);
        return out;
    }

    static Entity first() {
        return HERE.isEmpty() ? null : HERE.values().iterator().next();
    }

    static void clear() {
        HERE.clear();
        LOADED.clear();
    }

    static void load(BridgeWorld world, JsonArray entities) {
        clear();
        for (JsonElement e : entities == null ? new JsonArray() : entities) {
            JsonObject o = e.getAsJsonObject();
            ResourceLocation kind = KINDS.get(o.get("type").getAsString());
            if (kind == null || !(o.get("nbt") instanceof JsonObject)) {
                continue; // of a newer game, or another's mods
            }
            try {
                int id = o.get("id").getAsInt();
                Entity entity = KNOWN.get(id);
                boolean fresh = entity == null || entity.isDead || entity.world != world || !kind.equals(EntityList.getKey(entity));
                if (fresh) {
                    entity = EntityList.createEntityByIDFromName(kind, world);
                    entity.setEntityId(id);
                    KNOWN.put(id, entity);
                }
                NBTTagCompound told = (NBTTagCompound) tag(o.get("nbt"));
                NBTTagCompound now = entity.writeToNBT(new NBTTagCompound());
                for (String same : new String[] {"Pos", "Motion", "Rotation", "OnGround", "Health", "Fire", "Age", "Sheared", "Color", "Size", "Variant", "PickupDelay"}) {
                    if (told.hasKey(same) && (!now.hasKey(same) || told.getTagId(same) == now.getTagId(same))) {
                        now.setTag(same, told.getTag(same));
                    }
                }
                now.setBoolean("PersistenceRequired", true);
                if (told.getTagId("UUID") == 11 && told.getIntArray("UUID").length == 4) {
                    int[] was = told.getIntArray("UUID");
                    now.setUniqueId("UUID", new java.util.UUID((long) was[0] << 32 | was[1] & 0xFFFFFFFFL, (long) was[2] << 32 | was[3] & 0xFFFFFFFFL));
                }
                entity.readFromNBT(now);
                if (entity instanceof EntityItem item) {
                    item.setItem(Names.read(told.getCompoundTag("Item")));
                    if (item.getItem().isEmpty()) {
                        continue;
                    }
                }
                if (entity instanceof EntityLivingBase living) {
                    living.rotationYawHead = o.has("head") && !o.get("head").isJsonNull() ? o.get("head").getAsFloat() : entity.rotationYaw;
                    living.renderYawOffset = o.has("body") && !o.get("body").isJsonNull() ? o.get("body").getAsFloat() : entity.rotationYaw;
                }
                HERE.put(id, entity);
                LOADED.put(id, saved(entity));
                if (fresh) {
                    // shortcut: a mod that keeps one from appearing is not heard; ask as Horizon's own spawns when one is seen to
                    net.minecraftforge.common.MinecraftForge.EVENT_BUS.post(new net.minecraftforge.event.entity.EntityJoinWorldEvent(entity, world));
                }
            } catch (RuntimeException | LinkageError failed) {
                Bridge.once("Horizon's " + kind, failed);
            }
        }
    }

    /** A tick of the world: those gone from it are forgotten, and the mods hear of the others' tick. */
    static void tick(BridgeWorld world) {
        KNOWN.entrySet().removeIf(e -> e.getValue().world == world && !HERE.containsKey(e.getKey()));
        for (Entity entity : all()) {
            entity.ticksExisted++;
            if (entity instanceof EntityLivingBase living) {
                try {
                    net.minecraftforge.common.ForgeHooks.onLivingUpdate(living);
                } catch (RuntimeException | LinkageError e) {
                    Bridge.once("a mod's part in the tick of " + entity.getClass().getName(), e);
                }
            }
        }
    }

    /** One of Horizon's own, or a player, died: the mods take, change or add drops. */
    static void died(BridgeWorld world, BridgePlayer player, JsonObject request, JsonObject done) {
        JsonArray told = new JsonArray();
        for (String who : new String[] {"entity", "killer"}) {
            if (request.get(who) instanceof JsonObject) {
                told.add(request.get(who));
            }
        }
        load(world, told);
        try {
            boolean ofPlayer = !(request.get("entity") instanceof JsonObject);
            Entity dead = ofPlayer ? player : HERE.get(request.getAsJsonObject("entity").get("id").getAsInt());
            if (!(dead instanceof EntityLivingBase living)) {
                return;
            }
            Entity killer = !request.has("attacker") || request.get("attacker").isJsonNull() ? null
                    : request.get("killer") instanceof JsonObject k ? HERE.get(k.get("id").getAsInt()) : ofPlayer ? null : player;
            var source = Names.damage(request.get("type").getAsString(), killer);
            living.setHealth(0);
            if (!ofPlayer && killer == player && player != null) {
                living.attackingPlayer = player;
                living.recentlyHit = 100;
            }
            net.minecraftforge.common.ForgeHooks.onLivingDeath(living, source);
            List<EntityItem> were = new ArrayList<>(); // null for another version's item
            ArrayList<EntityItem> drops = new ArrayList<>();
            List<net.minecraft.item.ItemStack> stacks = new ArrayList<>();
            for (JsonElement drop : request.getAsJsonArray("drops")) {
                var stack = drop.isJsonNull() ? net.minecraft.item.ItemStack.EMPTY : Names.read(Names.parse(drop.getAsString()));
                EntityItem item = stack.isEmpty() ? null : new EntityItem(world, dead.posX, dead.posY, dead.posZ, stack);
                were.add(item);
                stacks.add(stack.copy());
                if (item != null) {
                    drops.add(item);
                }
            }
            int looting = net.minecraftforge.common.ForgeHooks.getLootingLevel(living, killer, source);
            boolean none = net.minecraftforge.common.ForgeHooks.onLivingDrops(living, source, drops, looting, request.get("recently_hit").getAsBoolean());
            JsonArray taken = new JsonArray();
            JsonArray added = new JsonArray();
            for (int i = 0; i < were.size(); i++) {
                EntityItem item = were.get(i);
                if (none || item != null && !(drops.contains(item) && net.minecraft.item.ItemStack.areItemStacksEqual(item.getItem(), stacks.get(i)))) {
                    taken.add(i);
                } else {
                    drops.remove(item);
                }
            }
            for (EntityItem item : drops) {
                if (!none && !item.getItem().isEmpty()) {
                    added.add(Names.write(item.getItem()).toString());
                }
            }
            done.add("taken", taken);
            done.add("added", added);
        } finally {
            clear();
        }
    }

    /** What both games keep alike of an entity, and the mods may change. */
    private static NBTTagCompound saved(Entity entity) {
        NBTTagCompound out = new NBTTagCompound();
        out.setTag("Pos", list(entity.posX, entity.posY, entity.posZ));
        out.setTag("Motion", list(entity.motionX, entity.motionY, entity.motionZ));
        out.setShort("Fire", (short) entity.fire);
        if (entity instanceof EntityLivingBase living) {
            out.setFloat("Health", living.getHealth());
        }
        if (entity instanceof EntityItem item) {
            out.setTag("Item", item.getItem().isEmpty() ? new NBTTagCompound() : Names.write(item.getItem()));
            out.setShort("PickupDelay", (short) item.pickupDelay);
        }
        return out;
    }

    static NBTTagList list(double... values) {
        NBTTagList out = new NBTTagList();
        for (double v : values) {
            out.appendTag(new NBTTagDouble(v));
        }
        return out;
    }

    static JsonArray changes() {
        JsonArray out = new JsonArray();
        HERE.forEach((id, entity) -> {
            JsonObject change = new JsonObject();
            change.addProperty("id", id);
            if (entity.isDead || entity instanceof EntityItem item && item.getItem().isEmpty()) {
                change.addProperty("gone", true);
                out.add(change);
                return;
            }
            NBTTagCompound before = LOADED.get(id);
            NBTTagCompound now = saved(entity);
            for (String key : before.getKeySet()) {
                if (before.getTag(key).equals(now.getTag(key))) {
                    now.removeTag(key);
                }
            }
            if (!now.isEmpty()) {
                change.add("nbt", json(now));
                out.add(change);
            }
        });
        return out;
    }

    /** An entity the mods' code adds to the world: Horizon makes it. */
    static void summon(BridgeWorld world, Entity entity) {
        JsonObject m = new JsonObject();
        if (entity instanceof EntityItem item) {
            if (item.getItem().isEmpty()) {
                return;
            }
            m = Bridge.tell(world, "item");
            item(m, item);
            BORN.put(item, m);
        } else {
            ResourceLocation kind = EntityList.getKey(entity);
            if (kind == null) {
                return; // drawn only, or kept by the mod itself
            }
            NBTTagCompound nbt = entity.writeToNBT(new NBTTagCompound());
            nbt.setString("id", kind.toString());
            if (Names.vanilla(kind)) {
                nbt = Names.later("ENTITY", nbt);
            } else {
                int[] id = {(int) (entity.getUniqueID().getMostSignificantBits() >> 32), (int) entity.getUniqueID().getMostSignificantBits(),
                    (int) (entity.getUniqueID().getLeastSignificantBits() >> 32), (int) entity.getUniqueID().getLeastSignificantBits()};
                nbt = new NBTTagCompound();
                nbt.setString("id", kind.toString());
                nbt.setIntArray("UUID", id);
                Creatures.adopt(entity);
                nbt.setTag("horizon:attachments", Creatures.kept(entity));
            }
            m = Bridge.tell(world, "entity");
            m.addProperty("type", nbt.getString("id"));
            nbt.removeTag("id");
            nbt.removeTag("Pos");
            m.addProperty("nbt", nbt.toString());
        }
        m.add("at", Bridge.array(entity.posX, entity.posY, entity.posZ));
    }

    // --- NBT as JSON that keeps its types ---

    static NBTBase tag(JsonElement json) {
        if (json.isJsonArray()) {
            NBTTagList list = new NBTTagList();
            json.getAsJsonArray().forEach(e -> list.appendTag(tag(e)));
            return list;
        }
        if (json.isJsonPrimitive()) {
            return new NBTTagString(json.getAsString());
        }
        Map.Entry<String, JsonElement> entry = json.getAsJsonObject().entrySet().iterator().next();
        JsonElement v = entry.getValue();
        switch (entry.getKey()) {
            case "C": {
                NBTTagCompound c = new NBTTagCompound();
                v.getAsJsonObject().entrySet().forEach(e -> c.setTag(e.getKey(), tag(e.getValue())));
                return c;
            }
            case "B":
                return new NBTTagByte(v.getAsByte());
            case "S":
                return new NBTTagShort(v.getAsShort());
            case "I":
                return new NBTTagInt(v.getAsInt());
            case "L":
                return new NBTTagLong(v.getAsLong());
            case "F":
                return new NBTTagFloat(v.getAsFloat());
            case "D":
                return new NBTTagDouble(v.getAsDouble());
            case "BA": {
                byte[] b = new byte[v.getAsJsonArray().size()];
                for (int i = 0; i < b.length; i++) {
                    b[i] = v.getAsJsonArray().get(i).getAsByte();
                }
                return new NBTTagByteArray(b);
            }
            case "IA": {
                int[] b = new int[v.getAsJsonArray().size()];
                for (int i = 0; i < b.length; i++) {
                    b[i] = v.getAsJsonArray().get(i).getAsInt();
                }
                return new NBTTagIntArray(b);
            }
            case "LA": {
                long[] b = new long[v.getAsJsonArray().size()];
                for (int i = 0; i < b.length; i++) {
                    b[i] = v.getAsJsonArray().get(i).getAsLong();
                }
                return new NBTTagLongArray(b);
            }
            default:
                throw new IllegalArgumentException("unknown tag " + entry.getKey());
        }
    }

    static JsonElement json(NBTBase tag) {
        JsonObject o = new JsonObject();
        if (tag instanceof NBTTagCompound c) {
            JsonObject fields = new JsonObject();
            for (String key : c.getKeySet()) {
                fields.add(key, json(c.getTag(key)));
            }
            o.add("C", fields);
        } else if (tag instanceof NBTTagList l) {
            JsonArray a = new JsonArray();
            for (int i = 0; i < l.tagCount(); i++) {
                a.add(json(l.get(i)));
            }
            return a;
        } else if (tag instanceof NBTTagString s) {
            return new JsonPrimitive(s.getString());
        } else if (tag instanceof NBTTagByte n) {
            o.addProperty("B", n.getByte());
        } else if (tag instanceof NBTTagShort n) {
            o.addProperty("S", n.getShort());
        } else if (tag instanceof NBTTagInt n) {
            o.addProperty("I", n.getInt());
        } else if (tag instanceof NBTTagLong n) {
            o.addProperty("L", n.getLong());
        } else if (tag instanceof NBTTagFloat n) {
            o.addProperty("F", n.getFloat());
        } else if (tag instanceof NBTTagDouble n) {
            o.addProperty("D", n.getDouble());
        } else if (tag instanceof NBTTagByteArray b) {
            JsonArray a = new JsonArray();
            for (byte x : b.getByteArray()) {
                a.add(x);
            }
            o.add("BA", a);
        } else if (tag instanceof NBTTagIntArray b) {
            JsonArray a = new JsonArray();
            for (int x : b.getIntArray()) {
                a.add(x);
            }
            o.add("IA", a);
        } else {
            JsonArray a = new JsonArray();
            for (long x : ((NBTTagLongArray) tag).data) {
                a.add(x);
            }
            o.add("LA", a);
        }
        return o;
    }
}
