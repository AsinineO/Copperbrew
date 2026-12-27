package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.nbt.NBTTagCompound;

/** Horizon's own entities near the players as the mods see them, and what the mods do to them ({@code BridgeNeighbours} of the newer games). */
final class Neighbours {
    private Neighbours() {
    }

    private static final Map<Integer, Entity> HERE = new LinkedHashMap<>();
    /** Every one seen before, still the same: mods keep what they know of a creature by it. */
    private static final Map<Integer, Entity> KNOWN = new LinkedHashMap<>();
    private static final Map<Integer, NBTTagCompound> LOADED = new LinkedHashMap<>();
    /** This game's kinds of vanilla entity, by 26.3's names. */
    private static final Map<String, String> KINDS = new LinkedHashMap<>();

    static {
        for (Object one : EntityList.stringToClassMapping.keySet()) {
            if (vanilla((String) one)) {
                NBTTagCompound old = new NBTTagCompound();
                old.setString("id", (String) one);
                KINDS.putIfAbsent(Names.later("ENTITY", old).getString("id"), (String) one);
            }
        }
    }

    /** Whether this game's own class is behind the name, and it is more than a base for others. */
    static boolean vanilla(String kind) {
        Class<?> type = (Class<?>) EntityList.stringToClassMapping.get(kind);
        return type.getName().startsWith("net.minecraft.") && !java.lang.reflect.Modifier.isAbstract(type.getModifiers());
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
            nbt.setTag("Item", Names.write(item.getEntityItem()));
            nbt.setShort("PickupDelay", (short) item.delayBeforeCanPickup);
            nbt.setTag("Motion", Snbt.list(item.motionX, item.motionY, item.motionZ));
            m.addProperty("nbt", Snbt.write(nbt));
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
                if (item.isDead || Names.empty(item.getEntityItem())) {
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
        out.removeIf(e -> e.worldObj != world || e.isDead);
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
            String kind = KINDS.get(o.get("type").getAsString());
            if (kind == null || !(o.get("nbt") instanceof JsonObject)) {
                continue; // of a newer game, or another's mods
            }
            try {
                int id = o.get("id").getAsInt();
                Entity entity = KNOWN.get(id);
                boolean fresh = entity == null || entity.isDead || entity.worldObj != world || !kind.equals(EntityList.getEntityString(entity));
                if (fresh) {
                    entity = EntityList.createEntityByName(kind, world);
                    entity.setEntityId(id);
                    KNOWN.put(id, entity);
                }
                NBTTagCompound told = (NBTTagCompound) Snbt.tag(o.get("nbt"));
                NBTTagCompound now = new NBTTagCompound();
                entity.writeToNBT(now);
                for (String same : new String[] {"Pos", "Motion", "Rotation", "OnGround", "Health", "Fire", "Age", "Sheared", "Color", "Size", "Variant", "PickupDelay"}) {
                    if (told.hasKey(same) && (!now.hasKey(same) || told.getTag(same).getId() == now.getTag(same).getId())) {
                        now.setTag(same, told.getTag(same));
                    }
                }
                now.setBoolean("PersistenceRequired", true);
                if (told.getIntArray("UUID").length == 4) {
                    int[] was = told.getIntArray("UUID");
                    now.setLong("UUIDMost", (long) was[0] << 32 | was[1] & 0xFFFFFFFFL);
                    now.setLong("UUIDLeast", (long) was[2] << 32 | was[3] & 0xFFFFFFFFL);
                }
                entity.readFromNBT(now);
                if (entity instanceof EntityItem item) {
                    item.setEntityItemStack(Names.read(told.getCompoundTag("Item")));
                    if (Names.empty(item.getEntityItem())) {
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
        KNOWN.entrySet().removeIf(e -> e.getValue().worldObj == world && !HERE.containsKey(e.getKey()));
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
                net.minecraft.item.ItemStack stack = drop.isJsonNull() ? null : Names.read(Names.parse(drop.getAsString()));
                EntityItem item = Names.empty(stack) ? null : new EntityItem(world, dead.posX, dead.posY, dead.posZ, stack);
                were.add(item);
                stacks.add(stack == null ? null : stack.copy());
                if (item != null) {
                    drops.add(item);
                }
            }
            int looting = killer instanceof EntityLivingBase by ? net.minecraft.enchantment.EnchantmentHelper.getLootingModifier(by) : 0;
            boolean none = net.minecraftforge.common.ForgeHooks.onLivingDrops(living, source, drops, looting, request.get("recently_hit").getAsBoolean(), 0);
            JsonArray taken = new JsonArray();
            JsonArray added = new JsonArray();
            for (int i = 0; i < were.size(); i++) {
                EntityItem item = were.get(i);
                if (none || item != null && !(drops.contains(item) && net.minecraft.item.ItemStack.areItemStacksEqual(item.getEntityItem(), stacks.get(i)))) {
                    taken.add(i);
                } else {
                    drops.remove(item);
                }
            }
            for (EntityItem item : drops) {
                if (!none && !Names.empty(item.getEntityItem())) {
                    added.add(Snbt.write(Names.write(item.getEntityItem())));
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
        out.setTag("Pos", Snbt.list(entity.posX, entity.posY, entity.posZ));
        out.setTag("Motion", Snbt.list(entity.motionX, entity.motionY, entity.motionZ));
        out.setShort("Fire", (short) entity.fire);
        if (entity instanceof EntityLivingBase living) {
            out.setFloat("Health", living.getHealth());
        }
        if (entity instanceof EntityItem item) {
            out.setTag("Item", Names.empty(item.getEntityItem()) ? new NBTTagCompound() : Names.write(item.getEntityItem()));
            out.setShort("PickupDelay", (short) item.delayBeforeCanPickup);
        }
        return out;
    }

    static JsonArray changes() {
        JsonArray out = new JsonArray();
        HERE.forEach((id, entity) -> {
            JsonObject change = new JsonObject();
            change.addProperty("id", id);
            if (entity.isDead || entity instanceof EntityItem item && Names.empty(item.getEntityItem())) {
                change.addProperty("gone", true);
                out.add(change);
                return;
            }
            NBTTagCompound before = LOADED.get(id);
            NBTTagCompound now = saved(entity);
            for (Object one : before.getKeySet()) {
                String key = (String) one;
                if (before.getTag(key).equals(now.getTag(key))) {
                    now.removeTag(key);
                }
            }
            if (!now.hasNoTags()) {
                change.add("nbt", Snbt.json(now));
                out.add(change);
            }
        });
        return out;
    }

    /** An entity the mods' code adds to the world: Horizon makes it. */
    static void summon(BridgeWorld world, Entity entity) {
        JsonObject m = new JsonObject();
        if (entity instanceof EntityItem item) {
            if (Names.empty(item.getEntityItem())) {
                return;
            }
            m = Bridge.tell(world, "item");
            item(m, item);
            BORN.put(item, m);
        } else {
            String kind = EntityList.getEntityString(entity);
            if (kind == null) {
                return; // drawn only, or kept by the mod itself
            }
            NBTTagCompound nbt = new NBTTagCompound();
            if (vanilla(kind)) {
                entity.writeToNBT(nbt);
                nbt.setString("id", kind);
                nbt = Names.later("ENTITY", nbt);
            } else {
                int[] id = {(int) (entity.getUniqueID().getMostSignificantBits() >> 32), (int) entity.getUniqueID().getMostSignificantBits(),
                    (int) (entity.getUniqueID().getLeastSignificantBits() >> 32), (int) entity.getUniqueID().getLeastSignificantBits()};
                nbt.setString("id", Creatures.id(kind));
                nbt.setIntArray("UUID", id);
                Creatures.adopt(entity);
                nbt.setTag("horizon:attachments", Creatures.kept(entity));
            }
            m = Bridge.tell(world, "entity");
            m.addProperty("type", nbt.getString("id"));
            nbt.removeTag("id");
            nbt.removeTag("Pos");
            m.addProperty("nbt", Snbt.write(nbt));
        }
        m.add("at", Bridge.array(entity.posX, entity.posY, entity.posZ));
    }
}
