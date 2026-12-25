package dev.copperbrew.old.game;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.copperbrew.old.Fixer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.block.Block;
import net.minecraft.block.properties.IProperty;
import net.minecraft.block.state.IBlockState;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.init.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.JsonToNBT;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTException;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.util.NonNullList;
import net.minecraft.util.ResourceLocation;

/**
 * Between this game's blocks and items and the names Horizon has for them. Vanilla's go through 26.3's
 * own world upgrader. A mod's block keeps its name and states; a mod's item keeps its name for its
 * first kind, and each other kind (its damage value N) is an item of its own there, {@code name.N}.
 */
final class Names {
    static final int DATA_VERSION = 1343;
    private static final Fixer FIXER = new Fixer(DATA_VERSION);

    private Names() {
    }

    // --- blocks ---

    private record Known(Map<String, String> properties, IBlockState state) {
    }

    private static final Map<IBlockState, String> STATES = new IdentityHashMap<>();
    private static final Map<String, IBlockState> BACK = new HashMap<>();
    /** Every known state by its block's name in 26.3, for a state with properties this game has not. */
    private static final Map<String, List<Known>> BY_BLOCK = new HashMap<>();

    static {
        for (Block block : Block.REGISTRY) {
            boolean vanilla = vanilla(block.getRegistryName());
            for (IBlockState state : block.getBlockState().getValidStates()) {
                Map<String, String> properties = new TreeMap<>();
                String name = block.getRegistryName().toString();
                if (vanilla) {
                    JsonObject now = later("BLOCK_STATE", described(state));
                    name = now.get("id").getAsString();
                    if (now.has("properties")) {
                        now.getAsJsonObject("properties").entrySet().forEach(e -> properties.put(e.getKey(), e.getValue().getAsString()));
                    }
                } else {
                    state.getProperties().forEach((p, v) -> properties.put(name(p), value(p, v)));
                }
                String text = text(name, properties);
                STATES.put(state, text);
                boolean saved = stored(state) == state;
                if (saved || !BACK.containsKey(text)) {
                    BACK.put(text, state);
                }
                List<Known> all = BY_BLOCK.computeIfAbsent(name, n -> new ArrayList<>());
                all.add(saved ? 0 : all.size(), new Known(properties, state));
            }
        }
    }

    static boolean vanilla(ResourceLocation id) {
        return id.getNamespace().equals("minecraft");
    }

    /** The state as this game's worlds keep it: without what is worked out from its surroundings each time. */
    @SuppressWarnings("deprecation")
    static IBlockState stored(IBlockState state) {
        try {
            return state.getBlock().getStateFromMeta(state.getBlock().getMetaFromState(state));
        } catch (RuntimeException e) {
            return state;
        }
    }

    private static JsonObject described(IBlockState state) {
        JsonObject out = new JsonObject();
        out.addProperty("Name", state.getBlock().getRegistryName().toString());
        JsonObject properties = new JsonObject();
        state.getProperties().forEach((p, v) -> properties.addProperty(p.getName(), text(p, v)));
        if (properties.size() > 0) {
            out.add("Properties", properties);
        }
        return out;
    }

    /** Saved data of this game as 26.3 has it. */
    static NBTTagCompound later(String type, NBTTagCompound value) {
        return parse(FIXER.fix("snbt", type, value.toString()));
    }

    /** A text of this game's; its own translations are part of Horizon's language files. */
    static JsonElement later(net.minecraft.util.text.ITextComponent text) {
        // shortcut: what a click or hovering does is left out, until a mod's message needs it
        return later(new JsonParser().parse(net.minecraft.util.text.ITextComponent.Serializer.componentToJson(text)));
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

    // --- particles and damage, by the names they have now ---

    private static final Map<String, String> PARTICLES = Map.ofEntries(Map.entry("explode", "poof"), Map.entry("largeexplode", "explosion"),
            Map.entry("hugeexplosion", "explosion_emitter"), Map.entry("fireworksSpark", "firework"), Map.entry("bubble", "bubble"), Map.entry("splash", "splash"),
            Map.entry("wake", "fishing"), Map.entry("suspended", "underwater"), Map.entry("depthsuspend", "mycelium"), Map.entry("crit", "crit"),
            Map.entry("magicCrit", "enchanted_hit"), Map.entry("smoke", "smoke"), Map.entry("largesmoke", "large_smoke"), Map.entry("spell", "effect"),
            Map.entry("instantSpell", "instant_effect"), Map.entry("witchMagic", "witch"), Map.entry("dripWater", "dripping_water"), Map.entry("dripLava", "dripping_lava"),
            Map.entry("angryVillager", "angry_villager"), Map.entry("happyVillager", "happy_villager"), Map.entry("townaura", "mycelium"), Map.entry("note", "note"),
            Map.entry("portal", "portal"), Map.entry("enchantmenttable", "enchant"), Map.entry("flame", "flame"), Map.entry("lava", "lava"), Map.entry("cloud", "cloud"),
            Map.entry("snowballpoof", "item_snowball"), Map.entry("snowshovel", "poof"), Map.entry("slime", "item_slime"), Map.entry("heart", "heart"),
            Map.entry("droplet", "rain"), Map.entry("dragonbreath", "dragon_breath"), Map.entry("endRod", "end_rod"), Map.entry("damageIndicator", "damage_indicator"),
            Map.entry("sweepAttack", "sweep_attack"), Map.entry("totem", "totem_of_undying"), Map.entry("spit", "spit"));

    /** The particle as a 26.3 command names it, or null where there is none like it. */
    static String particle(net.minecraft.util.EnumParticleTypes type, int... more) {
        String name = type.getParticleName();
        if (name.equals("blockcrack") || name.equals("blockdust")) {
            String state = more.length == 0 ? null : of(Block.getStateById(more[0]));
            if (state == null) {
                return null;
            }
            int end = state.indexOf('[');
            return "minecraft:block{block_state:\"" + (end < 0 ? state : state.substring(0, end)) + "\"}";
        }
        if (name.equals("iconcrack")) {
            Item item = more.length == 0 ? null : Item.getItemById(more[0]);
            return item == null ? null : "minecraft:item{item:\"" + id(new ItemStack(item, 1, more.length > 1 ? more[1] : 0)) + "\"}";
        }
        if (name.equals("reddust")) {
            return "minecraft:dust{color:[1.0,0.0,0.0],scale:1.0}";
        }
        String now = PARTICLES.get(name);
        return now == null ? null : "minecraft:" + now;
    }

    private static final String[][] DAMAGES = {{"inFire", "in_fire"}, {"onFire", "on_fire"}, {"lightningBolt", "lightning_bolt"}, {"hotFloor", "hot_floor"},
        {"inWall", "in_wall"}, {"outOfWorld", "out_of_world"}, {"flyIntoWall", "fly_into_wall"}, {"dragonBreath", "dragon_breath"}, {"fallingBlock", "falling_block"},
        {"mob", "mob_attack"}, {"player", "player_attack"}, {"indirectMagic", "indirect_magic"}, {"explosion.player", "player_explosion"}, {"anvil", "falling_anvil"}};
    private static final List<String> SAME = java.util.Arrays.asList("lava", "cramming", "drown", "starve", "cactus", "fall", "generic", "magic", "wither", "arrow", "thrown",
            "thorns", "explosion", "fireworks", "fireball");

    /** The damage type that is 26.3's for a hit of this game. */
    static String damage(net.minecraft.util.DamageSource source) {
        for (String[] pair : DAMAGES) {
            if (pair[0].equals(source.damageType)) {
                return "minecraft:" + pair[1];
            }
        }
        return "minecraft:" + (SAME.contains(source.damageType) ? source.damageType : source.isUnblockable() ? "magic" : "generic");
    }

    static net.minecraft.util.DamageSource damage(String type, net.minecraft.entity.Entity attacker) {
        String old = type.substring(type.indexOf(':') + 1);
        for (String[] pair : DAMAGES) {
            old = old.equals(pair[1]) ? pair[0] : old;
        }
        if (attacker instanceof net.minecraft.entity.player.EntityPlayer player) {
            return net.minecraft.util.DamageSource.causePlayerDamage(player);
        }
        if (attacker instanceof net.minecraft.entity.EntityLivingBase living) {
            return net.minecraft.util.DamageSource.causeMobDamage(living);
        }
        for (var known : new net.minecraft.util.DamageSource[] {net.minecraft.util.DamageSource.IN_FIRE, net.minecraft.util.DamageSource.ON_FIRE,
            net.minecraft.util.DamageSource.LAVA, net.minecraft.util.DamageSource.DROWN, net.minecraft.util.DamageSource.FALL, net.minecraft.util.DamageSource.OUT_OF_WORLD,
            net.minecraft.util.DamageSource.MAGIC, net.minecraft.util.DamageSource.WITHER, net.minecraft.util.DamageSource.IN_WALL, net.minecraft.util.DamageSource.CACTUS,
            net.minecraft.util.DamageSource.LIGHTNING_BOLT}) {
            if (known.damageType.equals(old)) {
                return known;
            }
        }
        return new net.minecraft.util.DamageSource(old);
    }

    private static JsonObject later(String type, JsonObject value) {
        return new JsonParser().parse(FIXER.fix("json", type, value.toString())).getAsJsonObject();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String text(IProperty property, Comparable<?> value) {
        return property.getName(value);
    }

    private static String safe(String name) {
        return name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
    }

    /** A mod's property, and one of its values, as Horizon may name them. */
    static String name(IProperty<?> property) {
        return safe(property.getName());
    }

    static String value(IProperty<?> property, Comparable<?> value) {
        return safe(text(property, value));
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

    static String of(IBlockState state) {
        String name = STATES.get(state);
        if (name == null) { // an extended state, with values only its model reads
            for (IBlockState plain : state.getBlock().getBlockState().getValidStates()) {
                if (plain.getProperties().equals(state.getProperties())) {
                    return STATES.get(plain);
                }
            }
        }
        return name;
    }

    /** The block Horizon calls this: a state of it without its properties. */
    static Block block(String id) {
        return state(id).getBlock();
    }

    /** The state Horizon names; bedrock for a block that is neither this game's nor a mod's here, so that nothing builds into it. */
    static IBlockState state(String text) {
        IBlockState exact = BACK.get(text);
        if (exact != null) {
            return exact;
        }
        int end = text.indexOf('[');
        String name = end < 0 ? text : text.substring(0, end);
        List<Known> all = BY_BLOCK.get(name);
        IBlockState best = name.endsWith("air") ? Blocks.AIR.getDefaultState() : Blocks.BEDROCK.getDefaultState();
        if (all != null) {
            Map<String, String> wanted = new HashMap<>();
            for (String pair : end < 0 ? new String[0] : text.substring(end + 1, text.length() - 1).split(",")) {
                String[] parts = pair.split("=", 2);
                wanted.put(parts[0].trim(), parts[1].trim());
            }
            long most = -1;
            for (Known known : all) {
                long same = known.properties.entrySet().stream().filter(e -> e.getValue().equals(wanted.get(e.getKey()))).count() * 2
                        + (known.state == known.state.getBlock().getDefaultState() ? 1 : 0); // what is not said is as usual
                if (same > most) {
                    most = same;
                    best = known.state;
                }
            }
        }
        BACK.put(text, best);
        return best;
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
        for (Item item : Item.REGISTRY) {
            Map<Integer, String> ids = new TreeMap<>();
            ResourceLocation id = item.getRegistryName();
            if (vanilla(id)) {
                for (int damage = 0; damage < (item.getHasSubtypes() ? 16 : 1); damage++) {
                    JsonObject stack = new JsonObject();
                    stack.addProperty("id", id.toString());
                    stack.addProperty("Count", 1);
                    stack.addProperty("Damage", damage);
                    String now = later("ITEM_STACK", stack).get("id").getAsString();
                    ids.put(damage, now);
                    KINDS.putIfAbsent(now, new Kind(item, damage));
                }
            } else {
                ids.put(0, id.toString());
                for (ItemStack stack : kinds(item)) {
                    if (item.getHasSubtypes()) {
                        ids.putIfAbsent(stack.getItemDamage(), id + "." + stack.getItemDamage());
                    }
                }
                ids.forEach((damage, name) -> KINDS.put(name, new Kind(item, damage)));
            }
            IDS.put(item, ids);
        }
    }

    /** What the creative screen has of an item. */
    static List<ItemStack> kinds(Item item) {
        NonNullList<ItemStack> all = NonNullList.create();
        try {
            item.getSubItems(CreativeTabs.SEARCH, all);
            for (CreativeTabs tab : item.getCreativeTabs()) {
                if (all.isEmpty() && tab != null) {
                    item.getSubItems(tab, all);
                }
            }
        } catch (RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the kinds of " + item.getRegistryName() + " were not read: " + e);
        }
        all.removeIf(stack -> stack.isEmpty() || stack.getItem() != item);
        return all;
    }

    /** The names of an item's kinds, by damage value. */
    static Map<Integer, String> ids(Item item) {
        return IDS.get(item);
    }

    static String id(ItemStack stack) {
        Map<Integer, String> ids = IDS.get(stack.getItem());
        String id = stack.getItem().getHasSubtypes() ? ids.get(stack.getItemDamage()) : null;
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
        NBTTagCompound out = plain.copy();
        out.setInteger("count", count);
        return out;
    }

    /** Where a stand-in keeps the item it stands for: one of another version's mods, which their code sees as a slot taken. */
    private static final String FOREIGN = "copperbrew_foreign_item";

    /** The id Horizon shows a stack by. */
    static String shown(ItemStack stack) {
        return stack.hasTagCompound() && stack.getTagCompound().hasKey(FOREIGN) ? stack.getTagCompound().getCompoundTag(FOREIGN).getString("id") : id(stack);
    }

    /** One of this game's stacks as 26.3 writes it. */
    static NBTTagCompound write(ItemStack stack) {
        if (stack.hasTagCompound() && stack.getTagCompound().hasKey(FOREIGN)) {
            return counted(stack.getTagCompound().getCompoundTag(FOREIGN), stack.getCount());
        }
        NBTTagCompound own = stack.writeToNBT(new NBTTagCompound());
        own.removeTag("Count");
        NBTTagCompound came = CAME.get(own.toString());
        if (came != null) {
            return counted(came, stack.getCount());
        }
        NBTTagCompound out = new NBTTagCompound();
        out.setString("id", id(stack));
        boolean vanilla = vanilla(stack.getItem().getRegistryName());
        if (stack.hasTagCompound() || own.hasKey("ForgeCaps") || vanilla && !stack.getItem().getHasSubtypes() && stack.getItemDamage() != 0) {
            own.setByte("Count", (byte) 1);
            NBTTagCompound now = parse(FIXER.fix("snbt", "ITEM_STACK", own.toString()));
            if (vanilla) {
                out.setString("id", now.getString("id"));
            }
            if (now.hasKey("components", 10)) {
                out.setTag("components", now.getTag("components"));
            }
        }
        if (!vanilla) {
            NBTTagCompound components = out.getCompoundTag("components");
            if (stack.getItem().isDamageable() && stack.getItemDamage() != 0) {
                components.setInteger("minecraft:damage", stack.getItemDamage());
            } else if (!kind(out.getString("id")).equals(new Kind(stack.getItem(), stack.getItemDamage()))) {
                NBTTagCompound data = components.getCompoundTag("minecraft:custom_data");
                data.setInteger(DAMAGE, stack.getItemDamage());
                components.setTag("minecraft:custom_data", data);
            }
            if (own.hasKey("ForgeCaps")) {
                NBTTagCompound data = components.getCompoundTag("minecraft:custom_data");
                data.setTag("ForgeCaps", own.getTag("ForgeCaps"));
                components.setTag("minecraft:custom_data", data);
            }
            if (!components.isEmpty()) {
                out.setTag("components", components);
            }
        }
        return counted(out, stack.getCount());
    }

    /** A stack Horizon wrote, as this game has it; a stand-in for an item it does not know. */
    static ItemStack read(NBTTagCompound written) {
        Kind kind = KINDS.get(written.getString("id"));
        int count = written.hasKey("count") ? written.getInteger("count") : 1;
        if (written.isEmpty() || kind != null && kind.item == net.minecraft.init.Items.AIR) {
            return ItemStack.EMPTY;
        }
        if (kind == null) {
            ItemStack foreign = new ItemStack(Blocks.BARRIER, count);
            foreign.setTagInfo(FOREIGN, written.copy());
            String id = written.getString("id");
            foreign.setStackDisplayName(id.substring(id.indexOf(':') + 1).replace('_', ' ').replace('/', ' '));
            return foreign;
        }
        NBTTagCompound components = written.getCompoundTag("components");
        NBTTagCompound tag = components.getCompoundTag("minecraft:custom_data").copy();
        int damage = kind.damage;
        if (components.hasKey("minecraft:damage")) {
            damage = components.getInteger("minecraft:damage");
        }
        if (tag.hasKey(DAMAGE)) {
            damage = tag.getInteger(DAMAGE);
            tag.removeTag(DAMAGE);
        }
        NBTTagCompound caps = tag.hasKey("ForgeCaps") ? tag.getCompoundTag("ForgeCaps") : null;
        tag.removeTag("ForgeCaps");
        if (components.hasKey("minecraft:custom_name")) {
            NBTBase name = components.getTag("minecraft:custom_name");
            NBTTagCompound display = tag.getCompoundTag("display");
            display.setString("Name", name instanceof NBTTagString plain ? plain.getString() : ((NBTTagCompound) name).getString("text"));
            tag.setTag("display", display);
        }
        enchantments(components, "minecraft:enchantments", tag, "ench");
        enchantments(components, "minecraft:stored_enchantments", tag, "StoredEnchantments");
        String potion = components.getCompoundTag("minecraft:potion_contents").getString("potion");
        if (!potion.isEmpty()) {
            tag.setString("Potion", potion);
        }
        ItemStack stack = new ItemStack(kind.item, count, damage, caps);
        if (!tag.isEmpty()) {
            stack.setTagCompound(tag);
        }
        NBTTagCompound came = written.copy();
        came.removeTag("count");
        NBTTagCompound own = stack.writeToNBT(new NBTTagCompound());
        own.removeTag("Count");
        CAME.put(own.toString(), came);
        return stack;
    }

    private static void enchantments(NBTTagCompound components, String from, NBTTagCompound tag, String to) {
        NBTTagCompound levels = components.getCompoundTag(from);
        NBTTagList list = new NBTTagList();
        for (String name : levels.getKeySet()) {
            var enchantment = net.minecraft.enchantment.Enchantment.getEnchantmentByLocation(name.replace("sweeping_edge", "sweeping"));
            if (enchantment != null) {
                NBTTagCompound one = new NBTTagCompound();
                one.setShort("id", (short) net.minecraft.enchantment.Enchantment.getEnchantmentID(enchantment));
                one.setShort("lvl", (short) levels.getInteger(name));
                list.appendTag(one);
            }
        }
        if (!list.isEmpty()) {
            tag.setTag(to, list);
        }
    }

    static NBTTagCompound parse(String snbt) {
        try {
            return JsonToNBT.getTagFromJson(snbt);
        } catch (NBTException e) {
            throw new IllegalArgumentException(snbt, e);
        }
    }

    static JsonElement json(String text) {
        return new JsonParser().parse(text);
    }
}
