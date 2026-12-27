package dev.copperbrew.old.game;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import net.minecraft.block.Block;
import net.minecraft.block.SoundType;
import net.minecraft.block.properties.IProperty;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.resources.I18n;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.entity.ai.attributes.AttributeModifier;
import net.minecraft.init.Blocks;
import net.minecraft.inventory.EntityEquipmentSlot;
import net.minecraft.item.Item;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemSword;
import net.minecraft.item.ItemTool;
import net.minecraft.item.crafting.CraftingManager;
import net.minecraft.item.crafting.FurnaceRecipes;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.EnumBlockRenderType;
import net.minecraft.util.NonNullList;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.common.crafting.IShapedRecipe;
import net.minecraftforge.oredict.OreDictionary;

/**
 * What Horizon needs to know of the mods, in the form the newer versions' exports have, and beside it
 * a folder ({@code <export>.layer}) of data and asset files as 26.3 reads them, for what the mods of
 * this version make in code or write in forms of its own.
 */
final class Export {
    static final BlockPos AT = new BlockPos(8, 64, 8);
    private final List<String> warnings = new ArrayList<>();
    private final Set<String> namespaces = new TreeSet<>();
    private final File layer;
    private final JsonObject names = new JsonObject();
    private final JsonObject keys = new JsonObject();
    private final Map<String, JsonArray> tags = new TreeMap<>();
    private final JsonArray files = new JsonArray();

    private Export(File layer) {
        this.layer = layer;
    }

    static String write(File file) throws Exception {
        Export export = new Export(new File(file.getPath() + ".layer"));
        JsonObject root = export.build();
        Files.write(file.toPath(), new Gson().toJson(root).getBytes(StandardCharsets.UTF_8));
        return root.getAsJsonArray("blocks").size() + " blocks, " + root.getAsJsonArray("items").size() + " items, "
                + root.getAsJsonArray("creative_tabs").size() + " creative tabs, " + export.warnings.size() + " warnings, " + export.files.size() + " files";
    }

    /** The recipes worked out by their code, with the kind Horizon knows them by. */
    private final JsonObject byCode = new JsonObject();

    /** A name by its key in 26.3, with the key the mods' language files have it under. */
    void name(String key, String text, String old) {
        names.addProperty(key, text);
        keys.addProperty(key, old);
    }

    void file(String path, JsonElement value) {
        file(path, new Gson().toJson(value).getBytes(StandardCharsets.UTF_8));
    }

    boolean has(String path) {
        return new File(layer, path).exists();
    }

    void file(String path, byte[] data) {
        File out = new File(layer, path);
        out.getParentFile().mkdirs();
        try {
            Files.write(out.toPath(), data);
            files.add(path);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String first;

    /** The namespace that holds the pictures: the first of the mods'. */
    static String namespace() {
        if (first == null) {
            Set<String> all = new TreeSet<>();
            Block.REGISTRY.getKeys().forEach(id -> all.add(id.getNamespace()));
            net.minecraft.item.Item.REGISTRY.getKeys().forEach(id -> all.add(id.getNamespace()));
            all.remove("minecraft");
            first = all.isEmpty() ? "minecraft" : all.iterator().next();
        }
        return first;
    }

    void warn(String what, Throwable e) {
        StackTraceElement[] trace = e.getStackTrace();
        warnings.add(what + ": " + e + (trace.length > 0 ? " at " + trace[0] : ""));
    }

    private JsonObject build() {
        Ores.check();
        JsonArray blocks = new JsonArray();
        JsonArray items = new JsonArray();
        JsonObject actions = new JsonObject();
        JsonObject properties = new JsonObject();
        for (Block block : Block.REGISTRY) {
            String id = block.getRegistryName().toString();
            if (Names.vanilla(block.getRegistryName())) {
                continue;
            }
            namespaces.add(block.getRegistryName().getNamespace());
            JsonArray own = new JsonArray();
            properties(block).forEach(p -> own.add(Names.name(p)));
            properties.add(id, own);
            try {
                blocks.add(block(block));
            } catch (RuntimeException | LinkageError e) {
                warn("block " + id + " left out", e);
            }
        }
        for (Item item : Item.REGISTRY) {
            if (Names.vanilla(item.getRegistryName())) {
                continue;
            }
            namespaces.add(item.getRegistryName().getNamespace());
            Names.ids(item).forEach((damage, id) -> {
                try {
                    ItemStack stack = new ItemStack(item, 1, damage);
                    JsonObject does = Items.export(stack);
                    if (does != null) {
                        actions.add(id, does);
                    }
                    names.addProperty("item." + id.replace(':', '.').replace('/', '.'), stack.getDisplayName());
                    keys.addProperty("item." + id.replace(':', '.').replace('/', '.'), stack.getTranslationKey() + ".name");
                    if (!blockItem(id, item)) {
                        items.add(item(id, stack));
                    }
                } catch (RuntimeException | LinkageError e) {
                    warn("item " + id + " left out", e);
                }
            });
        }
        JsonObject root = new JsonObject();
        root.addProperty("minecraft", "26.3");
        root.add("item_actions", actions);
        root.add("blocks", blocks);
        root.add("items", items);
        root.add("creative_tabs", tabs());
        root.add("block_properties", properties);
        recipes();
        root.add("common_tags", ores());
        JsonArray ids = new JsonArray();
        for (Item item : Item.REGISTRY) {
            Names.ids(item).values().forEach(ids::add);
        }
        root.add("item_ids", ids);
        Models models = new Models(this);
        root.add("baked_models", Sides.onClient(models::describe));
        root.add("block_tints", models.tints);
        tags.forEach((path, values) -> {
            JsonObject tag = new JsonObject();
            tag.addProperty("replace", false);
            tag.add("values", values);
            file("data/minecraft/tags/" + path + ".json", tag);
        });
        // The names in each language are put together with the mods' own files (scripts/older_data.py).
        JsonObject language = new JsonObject();
        language.add("names", names);
        language.add("keys", keys);
        root.add("languages", language);
        root.add("creatures", Creatures.describe(this));
        root.add("keys", Client.keys(this));
        Generation.export(this, root);
        for (String list : new String[] {"biome_regions", "custom_ingredients"}) {
            root.add(list, new JsonArray());
        }
        root.add("crafting_recipes", byCode);
        for (String table : new String[] {"biome_layouts", "loader_models", "creature_models"}) {
            root.add(table, new JsonObject());
        }
        JsonArray all = new JsonArray();
        namespaces.forEach(all::add);
        root.add("namespaces", all);
        root.addProperty("pictures", namespace()); // whose folder this game's own Minecraft pictures go in
        root.add("files", files);
        JsonArray warned = new JsonArray();
        warnings.forEach(warned::add);
        root.add("warnings", warned);
        return root;
    }

    // --- blocks ---

    private static final Map<SoundType, String> SOUNDS = new IdentityHashMap<>();

    static {
        SOUNDS.put(SoundType.WOOD, "oak_planks");
        SOUNDS.put(SoundType.GROUND, "gravel");
        SOUNDS.put(SoundType.PLANT, "short_grass");
        SOUNDS.put(SoundType.STONE, "stone");
        SOUNDS.put(SoundType.METAL, "iron_block");
        SOUNDS.put(SoundType.GLASS, "glass");
        SOUNDS.put(SoundType.CLOTH, "white_wool");
        SOUNDS.put(SoundType.SAND, "sand");
        SOUNDS.put(SoundType.SNOW, "snow_block");
        SOUNDS.put(SoundType.LADDER, "ladder");
        SOUNDS.put(SoundType.ANVIL, "anvil");
        SOUNDS.put(SoundType.SLIME, "slime_block");
    }

    static List<IProperty<?>> properties(Block block) {
        List<IProperty<?>> all = new ArrayList<>(block.getBlockState().getProperties());
        all.sort((a, b) -> Names.name(a).compareTo(Names.name(b)));
        return all;
    }

    static String key(IBlockState state, List<IProperty<?>> properties, boolean named) {
        List<String> parts = new ArrayList<>();
        for (IProperty<?> p : properties) {
            parts.add((named ? Names.name(p) + "=" : "") + Names.value(p, state.getValue(p)));
        }
        return String.join(",", parts);
    }

    /** Whether this is the block's own item, which its declaration makes. */
    private static boolean blockItem(String id, Item item) {
        return item instanceof ItemBlock && ((ItemBlock) item).getBlock().getRegistryName().toString().equals(id);
    }

    @SuppressWarnings("deprecation")
    private JsonObject block(Block block) {
        BridgeWorld world = BridgeServer.world(0);
        String id = block.getRegistryName().toString();
        List<IProperty<?>> properties = properties(block);
        IBlockState usual = block.getDefaultState();
        JsonObject out = new JsonObject();
        out.addProperty("id", id);
        out.addProperty("template", "minecraft:stone");
        out.addProperty("java_class", block.getClass().getName());
        boolean fluid = properties.size() == 1 && Fluids.horizons(block);
        if (fluid) {
            net.minecraftforge.fluids.Fluid of = ((net.minecraftforge.fluids.BlockFluidBase) block).getFluid();
            var atlas = net.minecraft.client.Minecraft.getMinecraft().getTextureMapBlocks();
            out.add("fluid", Fluids.told(block, Sprites.name(atlas.getAtlasSprite(of.getStill().toString()), "block"),
                    Sprites.name(atlas.getAtlasSprite(of.getFlowing().toString()), "block")));
        }
        out.addProperty("java_own_behaviour", !fluid); // it flows in Horizon
        // What it does nothing about, so that Horizon need not ask.
        boolean looks = overrides(block, Block.class, "func_176221_a");
        out.addProperty("java_neighbour", looks || overrides(block, Block.class, "func_189540_a") || overrides(block, Block.class, "onNeighborChange"));
        out.addProperty("java_shape", looks);
        out.addProperty("java_block_entity", block.hasTileEntity(usual));
        if (!properties.isEmpty()) {
            JsonObject declared = new JsonObject();
            JsonObject usually = new JsonObject();
            for (IProperty<?> p : properties) {
                Set<String> values = new java.util.LinkedHashSet<>();
                for (Comparable<?> value : p.getAllowedValues()) {
                    values.add(Names.value(p, value));
                }
                JsonObject one = new JsonObject();
                if (p.getValueClass() == Boolean.class) {
                    one.addProperty("type", "boolean");
                } else {
                    one.addProperty("type", "enum");
                    JsonArray all = new JsonArray();
                    values.forEach(all::add);
                    one.add("values", all);
                }
                declared.add(Names.name(p), one);
                usually.addProperty(Names.name(p), Names.value(p, usual.getValue(p)));
            }
            out.add("state_properties", declared);
            out.add("default_state", usually);
        }
        JsonObject p = new JsonObject();
        p.addProperty("hardness", block.blockHardness);
        p.addProperty("explosion_resistance", block.blockResistance / 5);
        p.addProperty("requires_tool", !usual.getMaterial().isToolNotRequired());
        p.addProperty("friction", block.slipperiness);
        p.addProperty("map_color", block.blockMapColor.colorIndex);
        String sounds = SOUNDS.get(block.getSoundType());
        if (sounds != null) {
            p.addProperty("sounds", "minecraft:" + sounds);
        }
        if (block.getBlockState().getValidStates().stream().anyMatch(s -> !s.isOpaqueCube())) { // one block may be many (a cable, a machine)
            p.addProperty("occludes", false);
        }
        if (block.getRenderType(usual) != EnumBlockRenderType.MODEL || Client.drawnByState(block)) {
            p.addProperty("render_shape", "INVISIBLE");
        }
        p.addProperty("push_reaction", switch (block.getPushReaction(usual)) {
            case DESTROY -> "POPPED";
            case BLOCK -> "IMMOVEABLE";
            case IGNORE -> "IGNORE_ENTITY";
            case PUSH_ONLY -> "PUSH";
            default -> block.hasTileEntity(usual) ? "IMMOVEABLE" : "PUSH_PULL";
        });
        p.addProperty("ignited_by_lava", usual.getMaterial().getCanBurn());
        p.addProperty("replaceable", usual.getMaterial().isReplaceable());
        p.addProperty("instrument", "HARP");
        p.addProperty("random_ticks", block.getTickRandomly());

        Map<String, JsonElement> light = new LinkedHashMap<>();
        Map<String, JsonElement> outline = new LinkedHashMap<>();
        Map<String, JsonElement> collision = new LinkedHashMap<>();
        List<IBlockState> states = block.getBlockState().getValidStates();
        JsonArray full = boxes(List.of(Block.FULL_BLOCK_AABB));
        for (IBlockState state : states) {
            String key = key(state, properties, false);
            light.put(key, new JsonPrimitive(block.getLightValue(state)));
            JsonArray shape = full;
            JsonArray solid = full;
            try {
                world.setBlockState(AT, state, 0);
                List<AxisAlignedBB> hit = new ArrayList<>();
                block.addCollisionBoxToList(state, world, AT, new AxisAlignedBB(AT).grow(1), hit, null, true);
                hit.replaceAll(box -> box.offset(-AT.getX(), -AT.getY(), -AT.getZ()));
                solid = boxes(hit);
                AxisAlignedBB box = block.getBoundingBox(state, world, AT);
                // What is hit is one box in this version; where that is all of the collision, its parts tell more.
                shape = hit.size() > 1 && box.equals(around(hit)) ? solid : boxes(box == null ? List.of() : List.of(box));
            } catch (RuntimeException | LinkageError e) {
                warn("the shape of " + state, e);
            } finally {
                world.removeTileEntity(AT);
                world.setBlockState(AT, Blocks.AIR.getDefaultState(), 0);
            }
            outline.put(key, shape);
            collision.put(key, solid);
        }
        if (new java.util.HashSet<>(light.values()).size() == 1) {
            p.add("light", light.values().iterator().next());
        } else {
            out.add("state_light", table(states, properties, light));
        }
        out.add("properties", p);
        out.add("shapes", table(states, properties, outline));
        if (!outline.equals(collision)) {
            out.add("collision_shapes", table(states, properties, collision));
        }
        Item item = Item.getItemFromBlock(block);
        boolean own = blockItem(id, item);
        out.addProperty("item", own);
        ItemStack stack = new ItemStack(item);
        String name = own ? stack.getDisplayName() : block.getLocalizedName();
        names.addProperty("block." + id.replace(':', '.').replace('/', '.'), name);
        keys.addProperty("block." + id.replace(':', '.').replace('/', '.'), (own ? stack.getTranslationKey() : block.getTranslationKey()) + ".name");
        if (own) {
            JsonObject components = components(stack);
            if (item.getItemStackLimit(stack) != 64) {
                components.addProperty("minecraft:max_stack_size", item.getItemStackLimit(stack));
            }
            if (components.size() > 0) {
                out.add("components", components);
            }
        }
        minedWith(id, block, usual);
        return out;
    }

    private static AxisAlignedBB around(List<AxisAlignedBB> boxes) {
        return boxes.stream().reduce(AxisAlignedBB::union).orElse(null);
    }

    private static double volume(AxisAlignedBB box) {
        return (box.maxX - box.minX) * (box.maxY - box.minY) * (box.maxZ - box.minZ);
    }

    /** At most the 16 boxes Horizon takes: the two that fill the least more together become one, until it fits. */
    private static JsonArray boxes(List<AxisAlignedBB> shape) {
        List<AxisAlignedBB> boxes = new ArrayList<>(shape);
        while (boxes.size() > 16) {
            int first = 0;
            int second = 1;
            double least = Double.MAX_VALUE;
            for (int i = 0; i < boxes.size(); i++) {
                for (int j = i + 1; j < boxes.size(); j++) {
                    double more = volume(boxes.get(i).union(boxes.get(j))) - volume(boxes.get(i)) - volume(boxes.get(j));
                    if (more < least) {
                        least = more;
                        first = i;
                        second = j;
                    }
                }
            }
            boxes.set(first, boxes.get(first).union(boxes.remove(second)));
        }
        JsonArray out = new JsonArray();
        for (AxisAlignedBB box : boxes) {
            if (volume(box) > 0) {
                JsonArray one = new JsonArray();
                for (double v : new double[] {box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ}) {
                    one.add(Math.round(v * 1e6) / 1e6);
                }
                out.add(one);
            }
        }
        return out;
    }

    /** The commonest value as {@code default}, the others by their states' values; by one property alone where that decides it. */
    private static JsonObject table(List<IBlockState> states, List<IProperty<?>> properties, Map<String, JsonElement> byState) {
        for (IProperty<?> p : properties) {
            List<IProperty<?>> one = List.of(p);
            Map<String, JsonElement> byValue = new LinkedHashMap<>();
            if (properties.size() > 1 && states.stream().allMatch(s -> {
                JsonElement value = byState.get(key(s, properties, false));
                JsonElement before = byValue.putIfAbsent(key(s, one, false), value);
                return before == null || before.equals(value);
            })) {
                return Tables.table(List.of(Names.name(p)), byValue);
            }
        }
        return Tables.table(properties.stream().map(Names::name).collect(java.util.stream.Collectors.toList()), byState);
    }

    private void tag(String path, String id) {
        tags.computeIfAbsent(path, k -> new JsonArray()).add(id);
    }

    private void minedWith(String id, Block block, IBlockState state) {
        String tool = block.getHarvestTool(state);
        if (tool == null) {
            var material = state.getMaterial();
            tool = material == net.minecraft.block.material.Material.ROCK || material == net.minecraft.block.material.Material.IRON
                    || material == net.minecraft.block.material.Material.ANVIL ? "pickaxe"
                    : material == net.minecraft.block.material.Material.WOOD || material == net.minecraft.block.material.Material.PLANTS
                    || material == net.minecraft.block.material.Material.VINE ? "axe"
                    : material == net.minecraft.block.material.Material.GROUND || material == net.minecraft.block.material.Material.SAND
                    || material == net.minecraft.block.material.Material.GRASS || material == net.minecraft.block.material.Material.CLAY
                    || material == net.minecraft.block.material.Material.SNOW ? "shovel" : null;
        }
        if (tool != null && Set.of("pickaxe", "axe", "shovel", "hoe").contains(tool)) {
            tag("block/mineable/" + tool, id);
            String level = switch (block.getHarvestLevel(state)) {
                case 1 -> "stone";
                case 2 -> "iron";
                case -1, 0 -> null;
                default -> "diamond";
            };
            if (level != null) {
                tag("block/needs_" + level + "_tool", id);
            }
        }
    }

    // --- items ---

    private static final String[] LEVELS = {"wooden", "stone", "iron", "diamond", "netherite"};

    private JsonObject item(String id, ItemStack stack) {
        Item item = stack.getItem();
        JsonObject out = new JsonObject();
        out.addProperty("id", id);
        String template = "stick";
        JsonObject components = components(stack);
        if (item instanceof ItemArmor armor) {
            template = "iron_" + switch (armor.armorType) {
                case HEAD -> "helmet";
                case CHEST -> "chestplate";
                case LEGS -> "leggings";
                default -> "boots";
            };
        } else {
            for (String tool : item.getToolClasses(stack)) {
                if (Set.of("pickaxe", "axe", "shovel").contains(tool)) {
                    String level = LEVELS[Math.max(0, Math.min(4, item.getHarvestLevel(stack, tool, null, null)))];
                    template = level + "_" + tool;
                    float speed = item instanceof ItemTool t ? t.efficiency : 6;
                    components.add("minecraft:tool", Names.json("{\"rules\":[{\"blocks\":\"#minecraft:incorrect_for_" + level
                            + "_tool\",\"correct_for_drops\":false},{\"blocks\":\"#minecraft:mineable/" + tool + "\",\"speed\":" + speed
                            + ",\"correct_for_drops\":true}]}"));
                }
            }
            if (item instanceof ItemSword) {
                template = "iron_sword";
            }
        }
        out.addProperty("template", "minecraft:" + template);
        out.addProperty("java_class", item.getClass().getName());
        if (item instanceof ItemArmor armor) {
            JsonObject worn = Sides.onClient(() -> Worn.of(armor, stack));
            if (worn != null) {
                out.add("java_worn", worn);
            }
        }
        if (item instanceof ItemBlock own) {
            out.addProperty("block", own.getBlock().getRegistryName().toString());
        }
        if (item.getItemStackLimit(stack) != (template.equals("stick") ? 64 : 1)) {
            out.addProperty("max_stack_size", item.getItemStackLimit(stack));
        }
        if (components.size() > 0) {
            out.add("components", components);
        }
        return out;
    }

    private static final Map<String, String> ATTRIBUTES = Map.of("generic.maxHealth", "max_health", "generic.knockbackResistance", "knockback_resistance",
            "generic.movementSpeed", "movement_speed", "generic.attackDamage", "attack_damage", "generic.attackSpeed", "attack_speed",
            "generic.armor", "armor", "generic.armorToughness", "armor_toughness", "generic.luck", "luck");

    private static JsonObject components(ItemStack stack) {
        Item item = stack.getItem();
        JsonObject out = new JsonObject();
        if (item.isDamageable()) {
            out.addProperty("minecraft:max_damage", item.getMaxDamage(stack));
        }
        int enchantability = item.getItemEnchantability(stack);
        if (enchantability > 0) {
            JsonObject value = new JsonObject();
            value.addProperty("value", enchantability);
            out.add("minecraft:enchantable", value);
        }
        JsonArray modifiers = new JsonArray();
        for (EntityEquipmentSlot slot : EntityEquipmentSlot.values()) {
            for (Map.Entry<String, AttributeModifier> e : item.getAttributeModifiers(slot, stack).entries()) {
                String attribute = ATTRIBUTES.get(e.getKey());
                if (attribute == null) {
                    continue;
                }
                AttributeModifier modifier = e.getValue();
                JsonObject one = new JsonObject();
                one.addProperty("type", "minecraft:" + attribute);
                one.addProperty("id", modifier.getID().equals(Item.ATTACK_DAMAGE_MODIFIER) ? "minecraft:base_attack_damage"
                        : modifier.getID().equals(Item.ATTACK_SPEED_MODIFIER) ? "minecraft:base_attack_speed"
                        : "copperbrew:" + attribute + "_" + slot.getName() + "_" + modifiers.size());
                one.addProperty("amount", modifier.getAmount());
                one.addProperty("operation", new String[] {"add_value", "add_multiplied_base", "add_multiplied_total"}[modifier.getOperation()]);
                one.addProperty("slot", slot.getName());
                modifiers.add(one);
            }
        }
        if (modifiers.size() > 0) {
            out.add("minecraft:attribute_modifiers", modifiers);
        }
        if (stack.hasTagCompound()) {
            NBTTagCompound more = Names.write(stack).getCompoundTag("components");
            if (more.hasKey("minecraft:custom_data")) {
                out.addProperty("minecraft:custom_data", more.getTag("minecraft:custom_data").toString());
            }
        }
        return out;
    }

    // --- creative tabs ---

    private JsonArray tabs() {
        JsonArray out = new JsonArray();
        for (CreativeTabs tab : CreativeTabs.CREATIVE_TAB_ARRAY) {
            if (tab == null || tab == CreativeTabs.SEARCH || tab == CreativeTabs.INVENTORY || tab == CreativeTabs.HOTBAR) {
                continue;
            }
            try {
                NonNullList<ItemStack> stacks = NonNullList.create();
                tab.displayAllRelevantItems(stacks);
                Set<String> ids = new java.util.LinkedHashSet<>();
                for (ItemStack stack : stacks) {
                    if (!stack.isEmpty() && !Names.vanilla(stack.getItem().getRegistryName())) {
                        ids.add(Names.id(stack));
                    }
                }
                if (ids.isEmpty()) {
                    continue;
                }
                String first = ids.iterator().next();
                boolean vanilla = tab.getIndex() < 12;
                JsonObject one = new JsonObject();
                one.addProperty("id", first.substring(0, first.indexOf(':')) + ":" + tab.getTabLabel().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_./-]", "_"));
                one.addProperty("title", vanilla ? "1.12.2: " + I18n.format(tab.getTranslationKey()) : I18n.format(tab.getTranslationKey()));
                ItemStack icon = tab.getIcon();
                one.addProperty("icon", icon.isEmpty() || Names.vanilla(icon.getItem().getRegistryName()) && vanilla ? first : Names.id(icon));
                JsonArray items = new JsonArray();
                ids.forEach(items::add);
                one.add("items", items);
                out.add(one);
            } catch (RuntimeException | LinkageError e) {
                warn("creative tab " + tab.getTabLabel() + " left out", e);
            }
        }
        return out;
    }

    // --- recipes ---

    private void recipes() {
        for (IRecipe recipe : CraftingManager.REGISTRY) {
            ResourceLocation id = recipe.getRegistryName();
            if (Names.vanilla(id)) {
                continue;
            }
            try {
                JsonObject made = recipe(recipe);
                if (made != null) {
                    file("data/" + id.getNamespace() + "/recipe/" + Recipes.id(recipe).split(":")[1] + ".json", made);
                }
            } catch (RuntimeException | LinkageError e) {
                warn("recipe " + id + " left out", e);
            }
        }
        for (Map.Entry<ItemStack, ItemStack> e : FurnaceRecipes.instance().getSmeltingList().entrySet()) {
            if (Names.vanilla(e.getKey().getItem().getRegistryName()) && Names.vanilla(e.getValue().getItem().getRegistryName())) {
                continue;
            }
            JsonObject out = new JsonObject();
            out.addProperty("type", "minecraft:smelting");
            out.addProperty("category", "misc");
            out.add("ingredient", ids(List.of(e.getKey())));
            out.add("result", Names.json(json(Names.write(e.getValue()))));
            out.addProperty("experience", FurnaceRecipes.instance().getSmeltingExperience(e.getValue()));
            out.addProperty("cookingtime", 200);
            String from = Names.id(e.getKey());
            String namespace = Names.vanilla(e.getKey().getItem().getRegistryName()) ? e.getValue().getItem().getRegistryName().getNamespace() : from.substring(0, from.indexOf(':'));
            file("data/" + namespace + "/recipe/smelting/" + from.replace(':', '_') + ".json", out);
        }
    }

    /** A recipe as a file, whatever class it is of: what it takes and makes is asked of it. */
    private JsonObject recipe(IRecipe recipe) {
        ItemStack result = recipe.getRecipeOutput();
        List<Ingredient> takes = recipe.getIngredients();
        if (result.isEmpty() || recipe.isDynamic() || takes.stream().allMatch(i -> i == Ingredient.EMPTY)) {
            if (Names.vanilla(recipe.getRegistryName())) {
                return null;
            }
            byCode.addProperty(Recipes.id(recipe), namespace() + ":by_code");
            JsonObject asked = new JsonObject();
            asked.addProperty("type", namespace() + ":by_code"); // Horizon asks this game about its grid (Recipes.craft)
            return asked;
        }
        JsonObject out = new JsonObject();
        List<JsonElement> each = new ArrayList<>();
        for (Ingredient one : takes) {
            JsonElement written = one == Ingredient.EMPTY ? null : ingredient(one);
            if (one != Ingredient.EMPTY && written == null) {
                return null; // nothing here is what it asks for
            }
            each.add(written);
        }
        out.addProperty("category", "misc");
        if (!recipe.getGroup().isEmpty()) {
            out.addProperty("group", recipe.getGroup());
        }
        if (recipe instanceof IShapedRecipe shaped) {
            out.addProperty("type", "minecraft:crafting_shaped");
            Map<JsonElement, Character> letters = new LinkedHashMap<>();
            JsonArray pattern = new JsonArray();
            int width = shaped.getRecipeWidth();
            for (int y = 0; y < shaped.getRecipeHeight(); y++) {
                StringBuilder row = new StringBuilder();
                for (int x = 0; x < width; x++) {
                    JsonElement one = each.get(y * width + x);
                    row.append(one == null ? ' ' : (char) letters.computeIfAbsent(one, k -> (char) ('A' + letters.size())));
                }
                pattern.add(row.toString());
            }
            JsonObject key = new JsonObject();
            letters.forEach((one, letter) -> key.add(letter.toString(), one));
            out.add("pattern", pattern);
            out.add("key", key);
        } else {
            out.addProperty("type", "minecraft:crafting_shapeless");
            JsonArray all = new JsonArray();
            each.stream().filter(java.util.Objects::nonNull).forEach(all::add);
            out.add("ingredients", all);
        }
        out.add("result", Names.json(json(Names.write(result))));
        return out;
    }

    /** A stack's data as JSON: text and names in quotes, numbers without their kind. */
    static String json(NBTTagCompound stack) {
        JsonObject out = new JsonObject();
        out.addProperty("id", stack.getString("id"));
        out.addProperty("count", stack.getInteger("count"));
        if (stack.hasKey("components")) {
            JsonObject components = new JsonObject();
            NBTTagCompound all = stack.getCompoundTag("components");
            for (String key : all.getKeySet()) {
                // A mod's data is taken as text, which keeps what kind of number each is.
                components.add(key, key.equals("minecraft:custom_data") ? new JsonPrimitive(all.getTag(key).toString()) : value(all.getTag(key)));
            }
            out.add("components", components);
        }
        return out.toString();
    }

    private static JsonElement value(net.minecraft.nbt.NBTBase tag) {
        if (tag instanceof NBTTagCompound table) {
            JsonObject out = new JsonObject();
            table.getKeySet().forEach(key -> out.add(key, value(table.getTag(key))));
            return out;
        }
        if (tag instanceof net.minecraft.nbt.NBTTagList list) {
            JsonArray out = new JsonArray();
            list.forEach(one -> out.add(value(one)));
            return out;
        }
        if (tag instanceof net.minecraft.nbt.NBTTagByte one) {
            return new JsonPrimitive(one.getByte());
        }
        return tag instanceof net.minecraft.nbt.NBTPrimitive number ? new JsonPrimitive(number.getDouble() == number.getLong() ? (Number) number.getLong() : number.getDouble())
                : new JsonPrimitive(tag instanceof net.minecraft.nbt.NBTTagString text ? text.getString() : tag.toString());
    }

    private static JsonElement ingredient(Ingredient ingredient) {
        // A dictionary name is the whole of it: whatever a mod of any version adds to that tag will do.
        if (ingredient instanceof net.minecraftforge.oredict.OreIngredient ore) {
            Object of = net.minecraftforge.fml.relauncher.ReflectionHelper.getPrivateValue(net.minecraftforge.oredict.OreIngredient.class, ore, "ores");
            for (String name : OreDictionary.getOreNames()) {
                if (of == OreDictionary.getOres(name) && !OreDictionary.getOres(name).isEmpty()) {
                    return new JsonPrimitive("#" + Ores.tag(name));
                }
            }
        }
        JsonArray ids = ids(List.of(ingredient.getMatchingStacks()));
        return ids.size() == 0 ? null : ids;
    }

    private static JsonArray ids(Collection<ItemStack> stacks) {
        Set<String> ids = new java.util.LinkedHashSet<>();
        for (ItemStack stack : stacks) {
            if (stack.getItemDamage() == OreDictionary.WILDCARD_VALUE) {
                ids.addAll(Names.ids(stack.getItem()).values());
            } else if (!stack.isEmpty()) {
                ids.add(Names.id(stack));
            }
        }
        ids.remove("minecraft:air");
        JsonArray out = new JsonArray();
        ids.forEach(out::add);
        return out;
    }

    /** The ore dictionary, as the tags every loader shares now. */
    private JsonObject ores() {
        JsonObject out = new JsonObject();
        for (String name : OreDictionary.getOreNames()) {
            String tag = Ores.tag(name);
            JsonArray ids = ids(OreDictionary.getOres(name));
            if (tag.startsWith("c:")) {
                String path = "item/" + tag.substring(2);
                if (out.has(path)) {
                    out.getAsJsonArray(path).addAll(ids);
                } else {
                    out.add(path, ids);
                }
            } else {
                for (JsonElement id : ids) {
                    if (!id.getAsString().startsWith("minecraft:")) {
                        tag("item/" + tag.substring(tag.indexOf(':') + 1), id.getAsString());
                    }
                }
            }
        }
        return out;
    }

    /** Whether {@code of} has its own version of this method of {@code Item}'s, by the name it runs by. */
    static boolean overrides(Object of, Class<?> base, String name) {
        for (Class<?> c = of.getClass(); c != base && c != ItemBlock.class && c != Object.class; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.getName().equals(name) && !method.isBridge()) {
                    return true;
                }
            }
        }
        return false;
    }
}
