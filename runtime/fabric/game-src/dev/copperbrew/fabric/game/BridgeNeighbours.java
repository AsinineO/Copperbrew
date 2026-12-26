package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.item.ItemEntity;

/**
 * Horizon's own entities near the players (dropped items, vanilla animals, arrows), as the mods'
 * code sees them while a dimension ticks: each is a real entity of its vanilla type, loaded from
 * the entity's saved data in Horizon. Whatever a mod changes on one (an item stack shrunk, a mob
 * set on fire) goes back to Horizon's entity as the saved fields that changed; one a mod removes
 * is removed from Horizon's world.
 *
 * Saved data comes as typed JSON: a compound {@code {"C":{...}}}, a list a JSON array, a string a
 * JSON string, other tags {@code {"B":1}} (byte), S, I, L, F, D, and BA, IA, LA for arrays.
 */
final class BridgeNeighbours {
    private BridgeNeighbours() {
    }

    /** Horizon's entity id of each stand-in, its stand-in, and its saved fields as loaded. */
    private static final Map<Integer, Entity> HERE = new LinkedHashMap<>();
    private static final Map<Integer, CompoundTag> LOADED = new HashMap<>();
    private static final boolean DEBUG = Boolean.getBoolean("copperbrew.debug.creatures");
    private static final java.util.Set<String> REPORTED = new java.util.HashSet<>();

    /** Every one seen before in each dimension, still the same: mods keep what they know of a creature by it. */
    private static final Map<String, Map<Integer, Entity>> KNOWN = new HashMap<>();

    /** Each one's saved data as Horizon sent it last. */
    private static final Map<Integer, JsonElement> SENT = new HashMap<>();

    /**
     * Whether {@code now} differs from what was sent {@code before} at most in where the entity is
     * and how it moves; the entity then follows.
     */
    private static boolean moved(Entity entity, JsonElement before, JsonElement now) {
        if (!(before instanceof JsonObject b && now instanceof JsonObject n && b.get("C") instanceof JsonObject was
                && n.get("C") instanceof JsonObject is) || !was.keySet().equals(is.keySet())) {
            return false;
        }
        for (var field : is.entrySet()) {
            if (!PLACE.contains(field.getKey()) && !field.getValue().equals(was.get(field.getKey()))) {
                if (DEBUG && REPORTED.add(field.getKey())) {
                    System.err.println("Copperbrew debug: read again for " + field.getKey() + ": " + was.get(field.getKey()) + " -> " + field.getValue());
                }
                return false;
            }
        }
        if (!(is.get("Pos") instanceof JsonArray pos && is.get("Rotation") instanceof JsonArray turn && is.get("Motion") instanceof JsonArray motion)) {
            return false;
        }
        entity.setPos(number(pos, 0), number(pos, 1), number(pos, 2));
        entity.xo = entity.getX();
        entity.yo = entity.getY();
        entity.zo = entity.getZ();
        entity.setYRot((float) number(turn, 0));
        entity.setXRot((float) number(turn, 1));
        entity.setDeltaMovement(number(motion, 0), number(motion, 1), number(motion, 2));
        entity.setOnGround(is.get("OnGround") instanceof JsonObject ground && ByteTag.valueOf((byte) 1).equals(tag(ground)));
        return true;
    }

    private static final java.util.Set<String> PLACE = java.util.Set.of("Pos", "Rotation", "Motion", "OnGround");

    /** A number of a list, whatever its kind ({@code {"D":1.5}}). */
    private static double number(JsonArray list, int at) {
        return list.get(at).getAsJsonObject().entrySet().iterator().next().getValue().getAsDouble();
    }

    static Entity here(int id) {
        return HERE.get(id);
    }

    /** A tick of the dimension: those gone from it are forgotten. */
    static void tick(BridgeLevel level) {
        KNOWN.computeIfAbsent(level.dimension().identifier().toString(), k -> new HashMap<>()).keySet().retainAll(HERE.keySet());
        SENT.keySet().retainAll(HERE.keySet());
    }

    static List<Entity> all() {
        return new ArrayList<>(HERE.values());
    }

    static void load(BridgeLevel level, JsonArray entities) {
        clear();
        if (entities == null) {
            return;
        }
        for (JsonElement e : entities) {
            JsonObject o = e.getAsJsonObject();
            int id = o.get("id").getAsInt();
            try {
                var type = BuiltInRegistries.ENTITY_TYPE.getValue(net.minecraft.resources.Identifier.parse(o.get("type").getAsString()));
                Map<Integer, Entity> known = KNOWN.computeIfAbsent(level.dimension().identifier().toString(), k -> new HashMap<>());
                Entity entity = known.get(id);
                boolean fresh = entity == null || entity.getType() != type || entity.isRemoved() || entity.level() != level;
                if (fresh) {
                    entity = type.create(level, EntitySpawnReason.LOAD);
                }
                if (entity == null) {
                    continue;
                }
                if (!fresh && moved(entity, SENT.get(id), o.get("nbt"))) {
                    // Only its place changed since the last tick: no need to read all of it again.
                } else if (o.get("nbt") instanceof JsonObject nbt && tag(nbt) instanceof CompoundTag saved) {
                    entity.load(net.minecraft.world.level.storage.TagValueInput.create(
                            net.minecraft.util.ProblemReporter.DISCARDING, level.registryAccess(), saved));
                }
                if (entity instanceof ItemEntity item && item.getItem().isEmpty()) {
                    continue; // The other loader's mods' item: empty only here, not used up.
                }
                entity.setId(id);
                HERE.put(id, entity);
                SENT.put(id, o.get("nbt"));
                LOADED.put(id, save(entity));
                known.put(id, entity);
                if (fresh) {
                    BridgeLives.joined(entity, level);
                }
                if (DEBUG && entity instanceof ItemEntity item && level.getGameTime() % 40 == 0) {
                    System.err.println("Copperbrew debug: item " + item.getItem() + " at " + item.blockPosition()
                            + " owner " + item.getOwner() + " in " + level.getBlockState(item.blockPosition()));
                }
            } catch (RuntimeException | LinkageError failed) {
                // A type the stand-in world cannot load: the mods do not see that one.
                if (REPORTED.add(o.get("type").getAsString())) {
                    System.err.println("Copperbrew: the mods cannot see Horizon's " + o.get("type").getAsString() + ": " + failed);
                }
            }
        }
    }

    /** What the mods changed: {@code [{id, gone}]} or {@code [{id, nbt: changed fields}]}. */
    static JsonArray changes() {
        JsonArray out = new JsonArray();
        for (var entry : HERE.entrySet()) {
            int id = entry.getKey();
            Entity entity = entry.getValue();
            JsonObject change = new JsonObject();
            change.addProperty("id", id);
            if (entity.isRemoved() || entity instanceof ItemEntity item && item.getItem().isEmpty()) {
                change.addProperty("gone", true);
                out.add(change);
                continue;
            }
            CompoundTag before = LOADED.get(id);
            CompoundTag now;
            try {
                now = save(entity);
            } catch (RuntimeException | LinkageError e) {
                continue;
            }
            CompoundTag changed = new CompoundTag();
            for (String key : now.keySet()) {
                Tag value = now.get(key);
                if (before == null || !value.equals(before.get(key))) {
                    changed.put(key, value);
                }
            }
            if (!changed.isEmpty()) {
                change.add("nbt", json(changed));
                out.add(change);
            }
        }
        return out;
    }

    static void clear() {
        HERE.clear();
        LOADED.clear();
    }

    private static CompoundTag save(Entity entity) {
        var out = net.minecraft.world.level.storage.TagValueOutput.createWithContext(
                net.minecraft.util.ProblemReporter.DISCARDING, entity.registryAccess());
        entity.saveWithoutId(out);
        return out.buildResult();
    }

    static Tag tag(JsonElement json) {
        if (json.isJsonArray()) {
            ListTag list = new ListTag();
            for (JsonElement e : json.getAsJsonArray()) {
                list.add(tag(e));
            }
            return list;
        }
        if (json.isJsonPrimitive()) {
            return StringTag.valueOf(json.getAsString());
        }
        var entry = json.getAsJsonObject().entrySet().iterator().next();
        JsonElement v = entry.getValue();
        return switch (entry.getKey()) {
            case "C" -> {
                CompoundTag c = new CompoundTag();
                for (var field : v.getAsJsonObject().entrySet()) {
                    c.put(field.getKey(), tag(field.getValue()));
                }
                yield c;
            }
            case "B" -> ByteTag.valueOf(v.getAsByte());
            case "S" -> ShortTag.valueOf(v.getAsShort());
            case "I" -> IntTag.valueOf(v.getAsInt());
            case "L" -> LongTag.valueOf(v.getAsLong());
            case "F" -> FloatTag.valueOf(v.getAsFloat());
            case "D" -> DoubleTag.valueOf(v.getAsDouble());
            case "BA" -> {
                JsonArray a = v.getAsJsonArray();
                byte[] b = new byte[a.size()];
                for (int i = 0; i < b.length; i++) {
                    b[i] = a.get(i).getAsByte();
                }
                yield new ByteArrayTag(b);
            }
            case "IA" -> {
                JsonArray a = v.getAsJsonArray();
                int[] b = new int[a.size()];
                for (int i = 0; i < b.length; i++) {
                    b[i] = a.get(i).getAsInt();
                }
                yield new IntArrayTag(b);
            }
            case "LA" -> {
                JsonArray a = v.getAsJsonArray();
                long[] b = new long[a.size()];
                for (int i = 0; i < b.length; i++) {
                    b[i] = a.get(i).getAsLong();
                }
                yield new LongArrayTag(b);
            }
            default -> throw new IllegalArgumentException("unknown tag " + entry.getKey());
        };
    }

    static JsonElement json(Tag tag) {
        JsonObject o = new JsonObject();
        switch (tag) {
            case CompoundTag c -> {
                JsonObject fields = new JsonObject();
                for (String key : c.keySet()) {
                    fields.add(key, json(c.get(key)));
                }
                o.add("C", fields);
            }
            case ListTag l -> {
                JsonArray a = new JsonArray();
                for (Tag t : l) {
                    a.add(json(t));
                }
                return a;
            }
            case StringTag s -> {
                return new JsonPrimitive(s.value());
            }
            case ByteTag b -> o.addProperty("B", b.byteValue());
            case ShortTag s -> o.addProperty("S", s.shortValue());
            case IntTag i -> o.addProperty("I", i.intValue());
            case LongTag l -> o.addProperty("L", l.longValue());
            case FloatTag f -> o.addProperty("F", f.floatValue());
            case DoubleTag d -> o.addProperty("D", d.doubleValue());
            case ByteArrayTag b -> {
                JsonArray a = new JsonArray();
                for (byte x : b.getAsByteArray()) {
                    a.add(x);
                }
                o.add("BA", a);
            }
            case IntArrayTag i -> {
                JsonArray a = new JsonArray();
                for (int x : i.getAsIntArray()) {
                    a.add(x);
                }
                o.add("IA", a);
            }
            case LongArrayTag l -> {
                JsonArray a = new JsonArray();
                for (long x : l.getAsLongArray()) {
                    a.add(x);
                }
                o.add("LA", a);
            }
            default -> throw new IllegalArgumentException("unknown tag " + tag);
        }
        return o;
    }
}
