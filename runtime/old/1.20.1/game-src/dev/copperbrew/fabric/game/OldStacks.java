package dev.copperbrew.fabric.game;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;

/** Stacks from before items had components, whose data was one tag: 26.3's back into that. */
final class OldStacks {
    /** This game's stacks by what 26.3 made of them, both without their count. */
    private static final Map<String, String> MADE = new ConcurrentHashMap<>();

    private OldStacks() {
    }

    /** Keeps what became of a stack. */
    static CompoundTag made(String here, CompoundTag now) {
        if (MADE.size() > 4096) {
            MADE.clear();
        }
        CompoundTag key = now.copy();
        key.remove("count");
        MADE.put(key.toString(), here);
        return now;
    }

    static CompoundTag earlier(CompoundTag stack, Map<String, String> names) {
        CompoundTag old = stack.copy();
        old.remove("count");
        String made = MADE.get(old.toString());
        if (made != null) {
            try {
                old = TagParser.parseTag(made);
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
                throw new IllegalStateException(e);
            }
        } else {
            old.putString("id", names.getOrDefault(old.getString("id"), old.getString("id")));
            CompoundTag tag = tag(old.getCompound("components"), names);
            old.remove("components");
            if (!tag.isEmpty()) {
                old.put("tag", tag);
            }
        }
        old.putByte("Count", (byte) Math.min(Then.number(stack, "count", 1), 127));
        return old;
    }

    private static CompoundTag tag(CompoundTag components, Map<String, String> names) {
        CompoundTag tag = components.getCompound("minecraft:custom_data").copy();
        for (String key : components.getAllKeys()) {
            Tag value = components.get(key);
            switch (key) {
                case "minecraft:damage" -> tag.put("Damage", value);
                case "minecraft:repair_cost" -> tag.put("RepairCost", value);
                case "minecraft:map_id" -> tag.put("map", value);
                case "minecraft:unbreakable" -> tag.putBoolean("Unbreakable", true);
                case "minecraft:custom_name" -> in(tag, "display").put("Name", text(value));
                case "minecraft:lore" -> {
                    ListTag lines = new ListTag();
                    if (value instanceof ListTag list) {
                        list.forEach(line -> lines.add(text(line)));
                    }
                    in(tag, "display").put("Lore", lines);
                }
                case "minecraft:dyed_color" -> in(tag, "display").put("color", value);
                case "minecraft:enchantments" -> tag.put("Enchantments", enchantments(value));
                case "minecraft:stored_enchantments" -> tag.put("StoredEnchantments", enchantments(value));
                case "minecraft:custom_model_data" -> {
                    if (value instanceof CompoundTag data && data.get("floats") instanceof ListTag numbers && !numbers.isEmpty()) {
                        tag.putInt("CustomModelData", (int) numbers.getFloat(0));
                    }
                }
                case "minecraft:potion_contents" -> {
                    if (value instanceof CompoundTag potion) {
                        put(tag, "Potion", potion.get("potion"));
                        put(tag, "CustomPotionColor", potion.get("custom_color"));
                    } else {
                        tag.put("Potion", value);
                    }
                }
                case "minecraft:block_entity_data" -> ((CompoundTag) value).getAllKeys()
                        .forEach(k -> in(tag, "BlockEntityTag").put(k, ((CompoundTag) value).get(k)));
                case "minecraft:entity_data" -> tag.put("EntityTag", value);
                case "minecraft:block_state" -> tag.put("BlockStateTag", value);
                case "minecraft:container" -> {
                    ListTag items = new ListTag();
                    for (Tag e : (ListTag) value) {
                        CompoundTag slot = (CompoundTag) e;
                        CompoundTag item = earlier(slot.getCompound("item"), names);
                        item.putByte("Slot", (byte) Then.number(slot, "slot", 0));
                        items.add(item);
                    }
                    in(tag, "BlockEntityTag").put("Items", items);
                }
                case "minecraft:bundle_contents" -> {
                    ListTag items = new ListTag();
                    ((ListTag) value).forEach(item -> items.add(earlier((CompoundTag) item, names)));
                    tag.put("Items", items);
                }
                default -> {
                    // shortcut: the rest (books, banners, fireworks) is only kept while the stack is unchanged
                }
            }
        }
        return tag;
    }

    private static void put(CompoundTag tag, String key, Tag value) {
        if (value != null) {
            tag.put(key, value);
        }
    }

    private static CompoundTag in(CompoundTag tag, String key) {
        CompoundTag inside = tag.getCompound(key);
        tag.put(key, inside);
        return inside;
    }

    private static ListTag enchantments(Tag value) {
        ListTag list = new ListTag();
        if (value instanceof CompoundTag levels) {
            for (String id : levels.getAllKeys()) {
                if (levels.get(id) instanceof NumericTag level) {
                    CompoundTag one = new CompoundTag();
                    one.putString("id", id);
                    one.putShort("lvl", level.getAsShort());
                    list.add(one);
                }
            }
        }
        return list;
    }

    private static Tag text(Tag component) {
        return StringTag.valueOf(component instanceof StringTag plain
                ? new com.google.gson.JsonPrimitive(plain.getAsString()).toString()
                : net.minecraft.nbt.NbtOps.INSTANCE.convertTo(com.mojang.serialization.JsonOps.INSTANCE, component).toString());
    }
}
