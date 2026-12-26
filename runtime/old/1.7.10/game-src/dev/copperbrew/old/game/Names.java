package dev.copperbrew.old.game;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.copperbrew.old.Fixer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.minecraft.block.Block;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.init.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.util.DamageSource;
import net.minecraft.util.IChatComponent;

/**
 * Between this game's blocks and items and the names Horizon has for them. Vanilla's go through 26.3's
 * own world upgrader. A mod's block keeps its name, with its metadata as a property; a mod's item keeps its
 * name for its first kind, and each other kind (its damage value N) is an item of its own there, {@code name.N}.
 */
final class Names {
    /** The version the upgrader takes every world of before 1.9 for. */
    private static final Fixer FIXER = new Fixer(99);
    static final String META = "meta";

    /** The property its number is Horizon's by. */
    static String meta(Block block) {
        return Fluids.horizons(block) ? "level" : META;
    }

    private Names() {
    }

    // --- names, which are in small letters now ---

    private static final Map<Object, String> NAMES = new IdentityHashMap<>();
    private static final Set<String> TAKEN = new HashSet<>();

    static String safe(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_./-]", "_");
    }

    /** A registry's name as Horizon can have it: {@code BuildCraft|Core:engineBlock} is {@code buildcraft_core:engineblock}. */
    private static String name(String kind, Object of, String registered) {
        return NAMES.computeIfAbsent(of, k -> {
            int end = registered.indexOf(':');
            String name = end < 0 ? "minecraft:" + safe(registered) : safe(registered.substring(0, end)).replace('/', '_') + ":" + safe(registered.substring(end + 1));
            while (!TAKEN.add(kind + name)) {
                name += "_";
            }
            return name;
        });
    }

    static String name(Block block) {
        return name("block ", block, String.valueOf(Block.blockRegistry.getNameForObject(block)));
    }

    static String name(Item item) {
        return name("item ", item, String.valueOf(Item.itemRegistry.getNameForObject(item)));
    }

    static boolean vanilla(String name) {
        return name.startsWith("minecraft:");
    }

    static boolean vanilla(Block block) {
        return vanilla(name(block));
    }

    static boolean vanilla(Item item) {
        return vanilla(name(item));
    }

    // --- blocks ---

    private record Known(Map<String, String> properties, State state) {
    }

    private static final Map<State, String> STATES = new IdentityHashMap<>();
    private static final Map<String, State> BACK = new HashMap<>();
    /** Every known state by its block's name in 26.3, for a state with properties this game has not. */
    private static final Map<String, List<Known>> BY_BLOCK = new HashMap<>();

    static {
        for (Object one : Block.blockRegistry) {
            Block block = (Block) one;
            for (int meta = 0; meta < 16; meta++) {
                Map<String, String> properties = new TreeMap<>();
                String name = name(block);
                State state = State.of(block, meta);
                if (vanilla(name)) {
                    JsonObject now = json(FIXER.fix("json", "BLOCK_NUMBER", String.valueOf(Block.getIdFromBlock(block) << 4 | meta))).getAsJsonObject();
                    name = now.get("id").getAsString();
                    if (now.has("properties")) {
                        now.getAsJsonObject("properties").entrySet().forEach(e -> properties.put(e.getKey(), e.getValue().getAsString()));
                    }
                } else {
                    properties.put(meta(block), String.valueOf(meta));
                }
                String text = text(name, properties);
                STATES.put(state, text);
                BACK.putIfAbsent(text, state);
                BY_BLOCK.computeIfAbsent(name, n -> new ArrayList<>()).add(new Known(properties, state));
            }
        }
    }

    private static String text(String name, Map<String, String> properties) {
        StringBuilder out = new StringBuilder(name);
        char next = '[';
        for (Map.Entry<String, String> e : properties.entrySet()) {
            out.append(next).append(e.getKey()).append('=').append(e.getValue());
            next = ',';
        }
        return next == '[' ? name : out.append(']').toString();
    }

    static String of(State state) {
        return STATES.get(state);
    }

    /** The block Horizon calls this: a state of it without its properties. */
    static Block block(String id) {
        return state(id).block;
    }

    /** The state Horizon names; bedrock for a block that is neither this game's nor a mod's here, so that nothing builds into it. */
    static State state(String text) {
        State exact = BACK.get(text);
        if (exact != null) {
            return exact;
        }
        int end = text.indexOf('[');
        String name = end < 0 ? text : text.substring(0, end);
        List<Known> all = BY_BLOCK.get(name);
        State best = name.endsWith("air") ? State.AIR : State.of(Blocks.bedrock, 0);
        if (all != null) {
            Map<String, String> wanted = new HashMap<>();
            for (String pair : end < 0 ? new String[0] : text.substring(end + 1, text.length() - 1).split(",")) {
                String[] parts = pair.split("=", 2);
                wanted.put(parts[0].trim(), parts[1].trim());
            }
            long most = -1;
            for (Known known : all) {
                long same = known.properties.entrySet().stream().filter(e -> e.getValue().equals(wanted.get(e.getKey()))).count();
                if (same > most) {
                    most = same;
                    best = known.state;
                }
            }
        }
        BACK.put(text, best);
        return best;
    }

    // --- data and texts ---

    /** Saved data of this game as 26.3 has it. */
    static NBTTagCompound later(String type, NBTTagCompound value) {
        return parse(FIXER.fix("snbt", type, Snbt.write(value)));
    }

    /** A text of this game's; its own translations are part of Horizon's language files. */
    static JsonElement later(IChatComponent text) {
        // shortcut: what a click or hovering does is left out, until a mod's message needs it
        return later(json(net.minecraft.util.IChatComponent.Serializer.componentToJson(text)));
    }

    private static JsonElement later(JsonElement text) {
        if (text instanceof JsonObject o) {
            o.remove("clickEvent");
            o.remove("hoverEvent");
            for (String inner : new String[] {"extra", "with"}) {
                if (o.has(inner)) {
                    o.getAsJsonArray(inner).forEach(Names::later);
                }
            }
        }
        return text;
    }

    static NBTTagCompound parse(String snbt) {
        return Snbt.parse(snbt);
    }

    @SuppressWarnings("deprecation")
    static JsonElement json(String text) {
        return new JsonParser().parse(text);
    }

    // --- particles, damage, sounds, effects ---

    /** The particle as a 26.3 command names it, or null where there is none like it. */
    static String particle(String type) {
        String[] parts = type.split("_");
        if (parts[0].equals("blockcrack") || parts[0].equals("blockdust")) {
            Block block = parts.length < 2 ? null : Block.getBlockById(Integer.parseInt(parts[1]));
            if (block == null) {
                return null;
            }
            String state = of(State.of(block, parts.length < 3 ? 0 : Integer.parseInt(parts[2])));
            int end = state.indexOf('[');
            return "minecraft:block{block_state:\"" + (end < 0 ? state : state.substring(0, end)) + "\"}";
        }
        if (parts[0].equals("iconcrack")) {
            Item item = parts.length < 2 ? null : Item.getItemById(Integer.parseInt(parts[1]));
            return item == null ? null : "minecraft:item{item:\"" + id(new ItemStack(item, 1, parts.length > 2 ? Integer.parseInt(parts[2]) : 0)) + "\"}";
        }
        return Words.particle(type);
    }

    static String damage(DamageSource source) {
        return Words.damage(source.damageType, source.isUnblockable());
    }

    static DamageSource damage(String type, net.minecraft.entity.Entity attacker) {
        if (attacker instanceof net.minecraft.entity.player.EntityPlayer player) {
            return DamageSource.causePlayerDamage(player);
        }
        if (attacker instanceof net.minecraft.entity.EntityLivingBase living) {
            return DamageSource.causeMobDamage(living);
        }
        String old = Words.was(type);
        for (DamageSource known : new DamageSource[] {DamageSource.inFire, DamageSource.onFire, DamageSource.lava, DamageSource.drown, DamageSource.fall,
            DamageSource.outOfWorld, DamageSource.magic, DamageSource.wither, DamageSource.inWall, DamageSource.cactus}) {
            if (known.damageType.equals(old)) {
                return known;
            }
        }
        return new DamageSource(old);
    }

    /** Where vanilla's old sounds are now, by how their names begin. */
    private static final String[][] SOUNDS = {{"random.click", "block.lever.click"}, {"random.pop", "entity.item.pickup"}, {"random.orb", "entity.experience_orb.pickup"},
        {"random.levelup", "entity.player.levelup"}, {"random.explode", "entity.generic.explode"}, {"random.fizz", "block.fire.extinguish"}, {"random.bow", "entity.arrow.shoot"},
        {"random.bowhit", "entity.arrow.hit"}, {"random.break", "entity.item.break"}, {"random.burp", "entity.player.burp"}, {"random.eat", "entity.generic.eat"},
        {"random.drink", "entity.generic.drink"}, {"random.door_open", "block.wooden_door.open"}, {"random.door_close", "block.wooden_door.close"},
        {"random.chestopen", "block.chest.open"}, {"random.chestclosed", "block.chest.close"}, {"random.anvil_use", "block.anvil.use"}, {"random.anvil_land", "block.anvil.land"},
        {"random.anvil_break", "block.anvil.destroy"}, {"random.splash", "entity.generic.splash"}, {"random.wood_click", "block.wooden_button.click_on"},
        {"random.successful_hit", "entity.arrow.hit_player"}, {"fire.ignite", "item.flintandsteel.use"}, {"fire.fire", "block.fire.ambient"}, {"liquid.lavapop", "block.lava.pop"},
        {"liquid.lava", "block.lava.ambient"}, {"liquid.water", "block.water.ambient"}, {"liquid.splash", "entity.generic.splash"}, {"tile.piston.out", "block.piston.extend"},
        {"tile.piston.in", "block.piston.contract"}, {"portal.portal", "block.portal.ambient"}, {"portal.travel", "block.portal.travel"}, {"portal.trigger", "block.portal.trigger"},
        {"ambient.weather.thunder", "entity.lightning_bolt.thunder"}, {"ambient.weather.rain", "weather.rain"}, {"ambient.cave.cave", "ambient.cave"},
        {"mob.ghast.fireball", "entity.ghast.shoot"}, {"mob.zombiepig.zpig", "entity.zombified_piglin."}, {"mob.enderdragon.", "entity.ender_dragon."},
        {"mob.endermen.portal", "entity.enderman.teleport"}, {"mob.endermen.", "entity.enderman."}, {"mob.magmacube.", "entity.magma_cube."}, {"mob.irongolem.throw", "entity.iron_golem.attack"},
        {"mob.irongolem.", "entity.iron_golem."}, {"mob.chicken.plop", "entity.chicken.egg"}, {"mob.zombie.woodbreak", "entity.zombie.break_wooden_door"},
        {"mob.zombie.wood", "entity.zombie.attack_wooden_door"}, {"mob.zombie.metal", "entity.zombie.attack_iron_door"}, {"mob.zombie.unfect", "entity.zombie_villager.converted"},
        {"mob.creeper.say", "entity.creeper.hurt"}, {"creeper.primed", "entity.creeper.primed"}, {"mob.horse.zombie.", "entity.zombie_horse."},
        {"mob.horse.skeleton.", "entity.skeleton_horse."}, {"mob.", "entity."}, {"game.tnt.primed", "entity.tnt.primed"}, {"game.player.", "entity.player."},
        {"game.neutral.", "entity.generic."}, {"game.hostile.", "entity.hostile."}, {"note.", "block.note_block."}};
    private static final String[][] STEPS = {{"stone", "stone"}, {"wood", "wood"}, {"gravel", "gravel"}, {"grass", "grass"}, {"cloth", "wool"}, {"sand", "sand"},
        {"snow", "snow"}, {"ladder", "ladder"}, {"glass", "glass"}, {"anvil", "anvil"}};

    /** A sound's name in Horizon. */
    static String sound(String name) {
        int end = name.indexOf(':');
        if (end >= 0 && !name.startsWith("minecraft:")) {
            return safe(name.substring(0, end)) + ":" + safe(name.substring(end + 1));
        }
        String old = name.substring(end + 1);
        for (String[] step : STEPS) {
            if (old.equals("step." + step[0])) {
                return "minecraft:block." + step[1] + ".step";
            }
            if (old.equals("dig." + step[0])) {
                return "minecraft:block." + step[1] + ".break";
            }
        }
        for (String[] pair : SOUNDS) {
            if (old.startsWith(pair[0])) {
                String now = pair[1] + old.substring(pair[0].length());
                now = now.replaceAll("\\.(say|idle|breathe|bark|meow|moan|breath)$", ".ambient").replaceAll("\\.(hit|scream)$", pair[1].startsWith("entity") ? ".hurt" : ".$1");
                return "minecraft:" + now;
            }
        }
        return "minecraft:" + safe(old);
    }

    private static final String[] EFFECTS = {"", "speed", "slowness", "haste", "mining_fatigue", "strength", "instant_health", "instant_damage", "jump_boost", "nausea",
        "regeneration", "resistance", "fire_resistance", "water_breathing", "invisibility", "blindness", "night_vision", "hunger", "weakness", "poison", "wither",
        "health_boost", "absorption", "saturation"};

    /** An effect by its number here; null for a mod's own. shortcut: those are left out, until the export tells Horizon of them. */
    static String effect(int number) {
        return number > 0 && number < EFFECTS.length ? "minecraft:" + EFFECTS[number] : null;
    }

    static int effect(String name) {
        for (int i = 1; i < EFFECTS.length; i++) {
            if (name.equals("minecraft:" + EFFECTS[i])) {
                return i;
            }
        }
        return 0;
    }

    private static final Map<String, Integer> ENCHANTMENTS = new HashMap<>();

    static {
        String[][] all = {{"protection", "fire_protection", "feather_falling", "blast_protection", "projectile_protection", "respiration", "aqua_affinity", "thorns"},
            {"sharpness", "smite", "bane_of_arthropods", "knockback", "fire_aspect", "looting"}, {"efficiency", "silk_touch", "unbreaking", "fortune"},
            {"power", "punch", "flame", "infinity"}};
        for (int i = 0; i < all.length; i++) {
            for (int j = 0; j < all[i].length; j++) {
                ENCHANTMENTS.put("minecraft:" + all[i][j], i * 16 + j);
            }
        }
        ENCHANTMENTS.put("minecraft:luck_of_the_sea", 61);
        ENCHANTMENTS.put("minecraft:lure", 62);
    }

    // --- items ---

    /** A kind of item: with its damage value where that tells kinds apart. */
    record Kind(Item item, int damage) {
    }

    private static final Map<Item, Map<Integer, String>> IDS = new IdentityHashMap<>();
    private static final Map<String, Kind> KINDS = new HashMap<>();
    /** Where a kind Horizon was never told of (a damage value a mod's code makes up) keeps its damage value. */
    private static final String DAMAGE = "copperbrew_damage";

    static {
        for (Object one : Item.itemRegistry) {
            Item item = (Item) one;
            Map<Integer, String> ids = new TreeMap<>();
            if (vanilla(item)) {
                for (int damage = 0; damage < (item.getHasSubtypes() ? 16 : 1); damage++) {
                    JsonObject stack = new JsonObject();
                    stack.add("id", new JsonPrimitive(Item.getIdFromItem(item)));
                    stack.addProperty("Count", 1);
                    stack.addProperty("Damage", damage);
                    String now = json(FIXER.fix("json", "ITEM_STACK", stack.toString())).getAsJsonObject().get("id").getAsString();
                    ids.put(damage, now);
                    KINDS.putIfAbsent(now, new Kind(item, damage));
                }
            } else {
                ids.put(0, name(item));
                for (ItemStack stack : kinds(item)) {
                    if (item.getHasSubtypes()) {
                        ids.putIfAbsent(stack.getMetadata(), name(item) + "." + stack.getMetadata());
                    }
                }
                ids.forEach((damage, name) -> KINDS.put(name, new Kind(item, damage)));
            }
            IDS.put(item, ids);
        }
    }

    /** What the creative screen has of an item. */
    static List<ItemStack> kinds(Item item) {
        List<ItemStack> all = new ArrayList<>();
        try {
            item.getSubItems(item, item.getCreativeTab(), all);
            for (CreativeTabs tab : item.getCreativeTabs()) {
                if (all.isEmpty() && tab != null) {
                    item.getSubItems(item, tab, all);
                }
            }
        } catch (RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the kinds of " + name(item) + " were not read: " + e);
        }
        all.removeIf(stack -> empty(stack) || stack.getItem() != item);
        return all;
    }

    static boolean empty(ItemStack stack) {
        return stack == null || stack.getItem() == null || stack.stackSize <= 0;
    }

    /** The names of an item's kinds, by damage value. */
    static Map<Integer, String> ids(Item item) {
        return IDS.get(item);
    }

    static String id(ItemStack stack) {
        Map<Integer, String> ids = IDS.get(stack.getItem());
        String id = stack.getItem().getHasSubtypes() ? ids.get(stack.getMetadata()) : null;
        return id != null ? id : ids.get(0);
    }

    static Kind kind(String id) {
        return KINDS.get(id);
    }

    // --- stacks ---

    /** Stacks as Horizon wrote them, by how this game writes them, both without their count: one that comes back unchanged has lost nothing. */
    private static final Map<String, NBTTagCompound> CAME = new java.util.LinkedHashMap<String, NBTTagCompound>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, NBTTagCompound> eldest) {
            return size() > 4096;
        }
    };

    private static NBTTagCompound counted(NBTTagCompound plain, int count) {
        NBTTagCompound out = (NBTTagCompound) plain.copy();
        out.setInteger("count", count);
        return out;
    }

    /** Where a stand-in keeps the item it stands for: one of another version's mods, which their code sees as a slot taken. */
    private static final String FOREIGN = "copperbrew_foreign_item";

    /** The id Horizon shows a stack by. */
    static String shown(ItemStack stack) {
        return stack.hasTagCompound() && stack.getTagCompound().hasKey(FOREIGN) ? stack.getTagCompound().getCompoundTag(FOREIGN).getString("id") : id(stack);
    }

    /** What a stack is besides its count, as this game writes it. */
    private static String own(ItemStack stack) {
        NBTTagCompound own = stack.writeToNBT(new NBTTagCompound());
        own.removeTag("Count");
        return Snbt.write(own);
    }

    /** One of this game's stacks as 26.3 writes it. */
    static NBTTagCompound write(ItemStack stack) {
        if (stack.hasTagCompound() && stack.getTagCompound().hasKey(FOREIGN)) {
            return counted(stack.getTagCompound().getCompoundTag(FOREIGN), stack.stackSize);
        }
        NBTTagCompound came = CAME.get(own(stack));
        if (came != null) {
            return counted(came, stack.stackSize);
        }
        NBTTagCompound out = new NBTTagCompound();
        out.setString("id", id(stack));
        boolean vanilla = vanilla(stack.getItem());
        if (stack.hasTagCompound() || vanilla && !stack.getItem().getHasSubtypes() && stack.getMetadata() != 0) {
            NBTTagCompound own = stack.writeToNBT(new NBTTagCompound());
            own.setByte("Count", (byte) 1);
            if (!vanilla) { // the upgrader knows only vanilla's numbers: the data goes as a stick's
                own.setShort("id", (short) 280);
                own.setShort("Damage", (short) 0);
            }
            NBTTagCompound now = later("ITEM_STACK", own);
            if (vanilla) {
                out.setString("id", now.getString("id"));
            }
            if (now.hasKey("components", 10)) {
                out.setTag("components", now.getTag("components"));
            }
        }
        if (!vanilla) {
            NBTTagCompound components = out.getCompoundTag("components");
            if (stack.getItem().isDamageable() && stack.getMetadata() != 0) {
                components.setInteger("minecraft:damage", stack.getMetadata());
            } else if (!kind(out.getString("id")).equals(new Kind(stack.getItem(), stack.getMetadata()))) {
                NBTTagCompound data = components.getCompoundTag("minecraft:custom_data");
                data.setInteger(DAMAGE, stack.getMetadata());
                components.setTag("minecraft:custom_data", data);
            }
            if (!components.hasNoTags()) {
                out.setTag("components", components);
            }
        }
        return counted(out, stack.stackSize);
    }

    /** A stack Horizon wrote, as this game has it (null for none); a stand-in for an item it does not know. */
    static ItemStack read(NBTTagCompound written) {
        String id = written.getString("id");
        int count = written.hasKey("count") ? written.getInteger("count") : 1;
        if (id.isEmpty() || id.equals("minecraft:air")) {
            return null;
        }
        Kind kind = KINDS.get(id);
        if (kind == null) {
            ItemStack foreign = new ItemStack(Blocks.bedrock, count);
            foreign.setTagInfo(FOREIGN, written.copy());
            foreign.setStackDisplayName(id.substring(id.indexOf(':') + 1).replace('_', ' ').replace('/', ' '));
            return foreign;
        }
        NBTTagCompound components = written.getCompoundTag("components");
        NBTTagCompound tag = (NBTTagCompound) components.getCompoundTag("minecraft:custom_data").copy();
        int damage = kind.damage;
        if (components.hasKey("minecraft:damage")) {
            damage = components.getInteger("minecraft:damage");
        }
        if (tag.hasKey(DAMAGE)) {
            damage = tag.getInteger(DAMAGE);
            tag.removeTag(DAMAGE);
        }
        if (components.hasKey("minecraft:custom_name")) {
            NBTBase name = components.getTag("minecraft:custom_name");
            NBTTagCompound display = tag.getCompoundTag("display");
            display.setString("Name", name instanceof NBTTagString plain ? plain.getString() : name instanceof NBTTagCompound text ? text.getString("text") : "");
            tag.setTag("display", display);
        }
        enchantments(components, "minecraft:enchantments", tag, "ench");
        enchantments(components, "minecraft:stored_enchantments", tag, "StoredEnchantments");
        ItemStack stack = new ItemStack(kind.item, count, damage);
        if (!tag.hasNoTags()) {
            stack.setTagCompound(tag);
        }
        NBTTagCompound came = (NBTTagCompound) written.copy();
        came.removeTag("count");
        CAME.put(own(stack), came);
        return stack;
    }

    private static void enchantments(NBTTagCompound components, String from, NBTTagCompound tag, String to) {
        NBTTagCompound levels = components.getCompoundTag(from);
        NBTTagList list = new NBTTagList();
        for (Object name : levels.getKeySet()) {
            Integer number = ENCHANTMENTS.get(name);
            if (number != null) {
                NBTTagCompound one = new NBTTagCompound();
                one.setShort("id", number.shortValue());
                one.setShort("lvl", (short) levels.getInteger((String) name));
                list.appendTag(one);
            }
        }
        if (list.tagCount() > 0) {
            tag.setTag(to, list);
        }
    }
}
