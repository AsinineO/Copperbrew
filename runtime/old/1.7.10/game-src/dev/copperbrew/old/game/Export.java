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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.resources.I18n;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.entity.ai.attributes.AttributeModifier;
import net.minecraft.item.Item;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemSword;
import net.minecraft.item.ItemTool;
import net.minecraft.item.crafting.CraftingManager;
import net.minecraft.item.crafting.FurnaceRecipes;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.item.crafting.ShapelessRecipes;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.AxisAlignedBB;
import net.minecraftforge.oredict.OreDictionary;
import net.minecraftforge.oredict.ShapedOreRecipe;
import net.minecraftforge.oredict.ShapelessOreRecipe;

/**
 * What Horizon needs to know of the mods, in the form the newer versions' exports have, and beside it
 * a folder ({@code <export>.layer}) of data and asset files as 26.3 reads them, for what the mods of
 * this version make in code or write in forms of its own.
 */
final class Export {
    /** Where a block is put to be looked at. */
    static At at = new At(8, 64, 8);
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
            for (Object block : Block.blockRegistry) {
                all.add(namespace(Names.name((Block) block)));
            }
            for (Object item : Item.itemRegistry) {
                all.add(namespace(Names.name((Item) item)));
            }
            all.remove("minecraft");
            first = all.isEmpty() ? "minecraft" : all.iterator().next();
        }
        return first;
    }

    static String namespace(String id) {
        return id.substring(0, id.indexOf(':'));
    }

    void warn(String what, Throwable e) {
        StackTraceElement[] trace = e.getStackTrace();
        warnings.add(what + ": " + e + (trace.length > 0 ? " at " + trace[0] : "")
            + java.util.Arrays.stream(trace).filter(f -> !f.getClassName().startsWith("java.")).findFirst().map(f -> " from " + f).orElse(""));
    }

    private JsonObject build() {
        Ores.check();
        JsonArray blocks = new JsonArray();
        JsonArray items = new JsonArray();
        JsonObject actions = new JsonObject();
        JsonObject properties = new JsonObject();
        for (Object one : Block.blockRegistry) {
            Block block = (Block) one;
            String id = Names.name(block);
            if (Names.vanilla(id)) {
                continue;
            }
            namespaces.add(namespace(id));
            JsonArray own = new JsonArray();
            own.add(new JsonPrimitive(Names.meta((Block) block)));
            properties.add(id, own);
            try {
                blocks.add(block(block));
            } catch (RuntimeException | LinkageError e) {
                warn("block " + id + " left out", e);
            }
        }
        for (Object one : Item.itemRegistry) {
            Item item = (Item) one;
            if (Names.vanilla(item)) {
                continue;
            }
            namespaces.add(namespace(Names.name(item)));
            Names.ids(item).forEach((damage, id) -> {
                try {
                    ItemStack stack = new ItemStack(item, 1, damage);
                    JsonObject does = Items.export(stack);
                    if (does != null) {
                        actions.add(id, does);
                    }
                    name("item." + id.replace(':', '.').replace('/', '.'), stack.getDisplayName(), stack.getUnlocalizedName() + ".name");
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
        for (Object item : Item.itemRegistry) {
            Names.ids((Item) item).values().forEach(id -> ids.add(new JsonPrimitive(id)));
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
        namespaces.forEach(ns -> all.add(new JsonPrimitive(ns)));
        root.add("namespaces", all);
        root.addProperty("pictures", namespace()); // whose folder this game's own Minecraft pictures go in
        root.add("files", files);
        JsonArray warned = new JsonArray();
        warnings.forEach(w -> warned.add(new JsonPrimitive(w)));
        root.add("warnings", warned);
        return root;
    }

    // --- blocks ---

    private static final Map<Block.SoundType, String> SOUNDS = new IdentityHashMap<>();

    static {
        SOUNDS.put(Block.soundTypeWood, "oak_planks");
        SOUNDS.put(Block.soundTypeGravel, "gravel");
        SOUNDS.put(Block.soundTypeGrass, "short_grass");
        SOUNDS.put(Block.soundTypeStone, "stone");
        SOUNDS.put(Block.soundTypePiston, "stone");
        SOUNDS.put(Block.soundTypeMetal, "iron_block");
        SOUNDS.put(Block.soundTypeGlass, "glass");
        SOUNDS.put(Block.soundTypeCloth, "white_wool");
        SOUNDS.put(Block.soundTypeSand, "sand");
        SOUNDS.put(Block.soundTypeSnow, "snow_block");
        SOUNDS.put(Block.soundTypeLadder, "ladder");
        SOUNDS.put(Block.soundTypeAnvil, "anvil");
    }

    /** Whether this is the block's own item, which its declaration makes. */
    private static boolean blockItem(String id, Item item) {
        return item instanceof ItemBlock && Names.name(Block.getBlockFromItem(item)).equals(id);
    }

    /** Takes the block away again; one that will not go is left there, and the next is looked at beside it. */
    static void clear(BridgeWorld world) {
        try {
            world.setBlock(at.x(), at.y(), at.z(), State.AIR.block, 0, 0);
            world.removeTileEntity(at.x(), at.y(), at.z());
        } catch (RuntimeException | LinkageError e) {
            at = new At(at.x(), at.y() + 2 < 250 ? at.y() + 2 : 64, at.z());
        }
    }

    @SuppressWarnings("unchecked")
    private JsonObject block(Block block) {
        BridgeWorld world = BridgeServer.world(0);
        String id = Names.name(block);
        JsonObject out = new JsonObject();
        out.addProperty("id", id);
        out.addProperty("template", "minecraft:stone");
        out.addProperty("java_class", block.getClass().getName());
        boolean fluid = Fluids.horizons(block);
        if (fluid) {
            out.add("fluid", Fluids.told(block, Sprites.name(Pictures.sprite(false, block.getIcon(1, 0)), "block"),
                    Sprites.name(Pictures.sprite(false, block.getIcon(2, 0)), "block")));
        }
        out.addProperty("java_own_behaviour", !fluid); // it flows in Horizon
        // What it does nothing about, so that Horizon need not ask.
        out.addProperty("java_neighbour", overrides(block, Block.class, "func_149695_a") || overrides(block, Block.class, "onNeighborChange"));
        out.addProperty("java_shape", false);
        boolean tile = false;
        JsonArray numbers = new JsonArray();
        for (int meta = 0; meta < 16; meta++) {
            tile |= block.hasTileEntity(meta);
            numbers.add(new JsonPrimitive(String.valueOf(meta)));
        }
        out.addProperty("java_block_entity", tile);
        JsonObject number = new JsonObject();
        number.addProperty("type", "enum");
        number.add("values", numbers);
        JsonObject declared = new JsonObject();
        declared.add(Names.meta(block), number);
        out.add("state_properties", declared);
        JsonObject usually = new JsonObject();
        usually.addProperty(Names.meta(block), "0");
        out.add("default_state", usually);
        Material material = block.getMaterial();
        JsonObject p = new JsonObject();
        p.addProperty("hardness", block.blockHardness);
        p.addProperty("explosion_resistance", block.blockResistance / 5);
        p.addProperty("requires_tool", !material.isToolNotRequired());
        p.addProperty("friction", block.slipperiness);
        p.addProperty("map_color", block.getMapColor(0).colorIndex);
        String sounds = SOUNDS.get(block.stepSound);
        if (sounds != null) {
            p.addProperty("sounds", "minecraft:" + sounds);
        }
        if (!block.isOpaqueCube()) {
            p.addProperty("occludes", false);
        }
        if (block.getRenderType() == -1 || Client.drawnByState(block)) {
            p.addProperty("render_shape", "INVISIBLE");
        }
        int push = block.getMobilityFlag();
        p.addProperty("push_reaction", push == 1 ? "POPPED" : push == 2 || tile ? "IMMOVEABLE" : "PUSH_PULL");
        p.addProperty("ignited_by_lava", material.getCanBurn());
        p.addProperty("replaceable", material.isReplaceable());
        p.addProperty("instrument", "HARP");
        p.addProperty("random_ticks", block.getTickRandomly());

        Map<String, JsonElement> light = new LinkedHashMap<>();
        Map<String, JsonElement> outline = new LinkedHashMap<>();
        Map<String, JsonElement> collision = new LinkedHashMap<>();
        JsonArray full = boxes(List.of(AxisAlignedBB.getBoundingBox(0, 0, 0, 1, 1, 1)));
        for (int meta = 0; meta < 16; meta++) {
            String key = String.valueOf(meta);
            JsonArray shape = full;
            JsonArray solid = full;
            int shines = block.getLightValue();
            int x = at.x();
            int y = at.y();
            int z = at.z();
            try {
                world.setBlock(x, y, z, block, meta, 0);
                shines = block.getLightValue(world, x, y, z);
                List<AxisAlignedBB> hit = new ArrayList<>();
                block.addCollisionBoxesToList(world, x, y, z, AxisAlignedBB.getBoundingBox(x - 1, y - 1, z - 1, x + 2, y + 2, z + 2), hit, null);
                hit.removeIf(java.util.Objects::isNull);
                hit.replaceAll(box -> box.getOffsetBoundingBox(-x, -y, -z));
                solid = boxes(hit);
                block.setBlockBoundsBasedOnState(world, x, y, z);
                AxisAlignedBB box = AxisAlignedBB.getBoundingBox(block.getBlockBoundsMinX(), block.getBlockBoundsMinY(), block.getBlockBoundsMinZ(),
                        block.getBlockBoundsMaxX(), block.getBlockBoundsMaxY(), block.getBlockBoundsMaxZ());
                // What is hit is one box in this version; where that is all of the collision, its parts tell more.
                shape = hit.size() > 1 && box.toString().equals(around(hit).toString()) ? solid : boxes(List.of(box));
            } catch (RuntimeException | LinkageError e) {
                warn("the shape of " + id + "/" + meta, e);
            } finally {
                clear(world);
            }
            light.put(key, new JsonPrimitive(shines));
            outline.put(key, shape);
            collision.put(key, solid);
        }
        List<String> by = List.of(Names.meta(block));
        if (new java.util.HashSet<>(light.values()).size() == 1) {
            p.add("light", light.values().iterator().next());
        } else {
            out.add("state_light", Tables.table(by, light));
        }
        out.add("properties", p);
        out.add("shapes", Tables.table(by, outline));
        if (!outline.equals(collision)) {
            out.add("collision_shapes", Tables.table(by, collision));
        }
        Item item = Item.getItemFromBlock(block);
        boolean own = item != null && blockItem(id, item) && id.equals(Names.ids(item).get(0));
        out.addProperty("item", own);
        String key = "block." + id.replace(':', '.').replace('/', '.');
        if (own) {
            ItemStack stack = new ItemStack(item);
            name(key, stack.getDisplayName(), stack.getUnlocalizedName() + ".name");
            JsonObject components = components(stack);
            if (item.getItemStackLimit(stack) != 64) {
                components.addProperty("minecraft:max_stack_size", item.getItemStackLimit(stack));
            }
            if (components.size() > 0) {
                out.add("components", components);
            }
        } else {
            name(key, block.getLocalizedName(), block.getUnlocalizedName() + ".name");
        }
        minedWith(id, block);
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
                    one.add(new JsonPrimitive(Math.round(v * 1e6) / 1e6));
                }
                out.add(one);
            }
        }
        return out;
    }

    private void tag(String path, String id) {
        tags.computeIfAbsent(path, k -> new JsonArray()).add(new JsonPrimitive(id));
    }

    private void minedWith(String id, Block block) {
        String tool = block.getHarvestTool(0);
        if (tool == null) {
            Material material = block.getMaterial();
            tool = Set.of(Material.rock, Material.iron, Material.anvil).contains(material) ? "pickaxe"
                    : Set.of(Material.wood, Material.plants, Material.vine).contains(material) ? "axe"
                    : Set.of(Material.ground, Material.sand, Material.grass, Material.clay, Material.snow).contains(material) ? "shovel" : null;
        }
        if (tool != null && Set.of("pickaxe", "axe", "shovel", "hoe").contains(tool)) {
            tag("block/mineable/" + tool, id);
            String level = switch (block.getHarvestLevel(0)) {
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
            template = "iron_" + new String[] {"helmet", "chestplate", "leggings", "boots"}[armor.armorType];
        } else {
            for (String tool : item.getToolClasses(stack)) {
                if (Set.of("pickaxe", "axe", "shovel").contains(tool)) {
                    String level = LEVELS[Math.max(0, Math.min(4, item.getHarvestLevel(stack, tool)))];
                    template = level + "_" + tool;
                    float speed = item instanceof ItemTool t ? t.efficiencyOnProperMaterial : 6;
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
        if (item instanceof ItemBlock) {
            out.addProperty("block", Names.name(Block.getBlockFromItem(item)));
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
            "generic.movementSpeed", "movement_speed", "generic.attackDamage", "attack_damage");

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
        for (Object one : item.getAttributeModifiers(stack).entries()) {
            Map.Entry<?, ?> e = (Map.Entry<?, ?>) one;
            String attribute = ATTRIBUTES.get(e.getKey());
            if (attribute != null) {
                AttributeModifier modifier = (AttributeModifier) e.getValue();
                JsonObject told = new JsonObject();
                told.addProperty("type", "minecraft:" + attribute);
                told.addProperty("id", modifier.getID().equals(Item.itemModifierUUID) ? "minecraft:base_attack_damage" : "copperbrew:" + attribute + "_" + modifiers.size());
                told.addProperty("amount", modifier.getAmount());
                told.addProperty("operation", new String[] {"add_value", "add_multiplied_base", "add_multiplied_total"}[modifier.getOperation()]);
                told.addProperty("slot", "mainhand");
                modifiers.add(told);
            }
        }
        if (modifiers.size() > 0) {
            out.add("minecraft:attribute_modifiers", modifiers);
        }
        if (stack.hasTagCompound()) {
            NBTTagCompound more = Names.write(stack).getCompoundTag("components");
            if (more.hasKey("minecraft:custom_data")) {
                out.addProperty("minecraft:custom_data", Snbt.write(more.getTag("minecraft:custom_data")));
            }
        }
        return out;
    }

    // --- creative tabs ---

    private JsonArray tabs() {
        JsonArray out = new JsonArray();
        for (CreativeTabs tab : CreativeTabs.creativeTabArray) {
            if (tab == null || tab == CreativeTabs.tabAllSearch || tab == CreativeTabs.tabInventory) {
                continue;
            }
            try {
                List<ItemStack> stacks = new ArrayList<>();
                tab.displayAllReleventItems(stacks);
                Set<String> ids = new LinkedHashSet<>();
                for (ItemStack stack : stacks) {
                    if (!Names.empty(stack) && !Names.vanilla(stack.getItem())) {
                        ids.add(Names.id(stack));
                    }
                }
                if (ids.isEmpty()) {
                    continue;
                }
                String first = ids.iterator().next();
                boolean vanilla = tab.getTabIndex() < 12;
                JsonObject one = new JsonObject();
                one.addProperty("id", first.substring(0, first.indexOf(':')) + ":" + Names.safe(tab.getTabLabel()));
                one.addProperty("title", vanilla ? "1.7.10: " + I18n.format(tab.getTranslatedTabLabel()) : I18n.format(tab.getTranslatedTabLabel()));
                ItemStack icon = tab.getIconItemStack();
                one.addProperty("icon", Names.empty(icon) || Names.vanilla(icon.getItem()) && vanilla ? first : Names.id(icon));
                JsonArray items = new JsonArray();
                ids.forEach(id -> items.add(new JsonPrimitive(id)));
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
        List<?> all = CraftingManager.getInstance().getRecipeList();
        for (int n = 0; n < all.size(); n++) {
            IRecipe recipe = (IRecipe) all.get(n);
            try {
                JsonObject made = recipe(recipe, n);
                if (made != null) {
                    String id = Recipes.id(n);
                    file("data/" + namespace(id) + "/recipe/" + id.substring(id.indexOf(':') + 1) + ".json", made);
                }
            } catch (RuntimeException | LinkageError e) {
                warn("recipe " + n + " (" + recipe.getClass().getName() + ") left out", e);
            }
        }
        for (Object one : FurnaceRecipes.smeltingBase.getSmeltingList().entrySet()) {
            Map.Entry<?, ?> e = (Map.Entry<?, ?>) one;
            ItemStack takes = (ItemStack) e.getKey();
            ItemStack gives = (ItemStack) e.getValue();
            if (Names.empty(takes) || Names.empty(gives) || Names.vanilla(takes.getItem()) && Names.vanilla(gives.getItem())) {
                continue;
            }
            JsonObject out = new JsonObject();
            out.addProperty("type", "minecraft:smelting");
            out.addProperty("category", "misc");
            out.add("ingredient", ids(List.of(takes)));
            out.add("result", result(gives));
            out.addProperty("experience", FurnaceRecipes.smeltingBase.getSmeltingExperience(gives));
            out.addProperty("cookingtime", 200);
            String from = Names.id(takes);
            file("data/" + namespace(Names.vanilla(takes.getItem()) ? Names.id(gives) : from) + "/recipe/smelting/" + from.replace(':', '_') + ".json", out);
        }
    }

    /** A stack as a recipe's file writes one; a mod's data as text, which keeps what kind of number each is. */
    private static JsonObject result(ItemStack stack) {
        NBTTagCompound told = Names.write(stack);
        JsonObject out = new JsonObject();
        out.addProperty("id", told.getString("id"));
        out.addProperty("count", stack.stackSize);
        if (told.hasKey("components")) {
            NBTTagCompound all = told.getCompoundTag("components");
            JsonObject components = new JsonObject();
            for (Object key : all.getKeySet()) {
                NBTBase one = all.getTag((String) key);
                components.add((String) key, key.equals("minecraft:custom_data") ? new JsonPrimitive(Snbt.write(one)) : Snbt.plain(one));
            }
            out.add("components", components);
        }
        return out;
    }

    /** A recipe of the game's or Forge's kinds as a file; one of a mod's own kind is worked out here when Horizon asks. */
    private JsonObject recipe(IRecipe recipe, int number) {
        ItemStack result = recipe.getRecipeOutput();
        Class<?> kind = recipe.getClass();
        Object[] takes = kind == ShapedRecipes.class ? ((ShapedRecipes) recipe).recipeItems
                : kind == ShapelessRecipes.class ? ((ShapelessRecipes) recipe).recipeItems.toArray()
                : kind == ShapedOreRecipe.class ? ((ShapedOreRecipe) recipe).getInput()
                : kind == ShapelessOreRecipe.class ? ((ShapelessOreRecipe) recipe).getInput().toArray() : null;
        if (takes == null || Names.empty(result)) {
            if (kind.getName().startsWith("net.minecraft")) {
                return null;
            }
            byCode.addProperty(Recipes.id(number), namespace() + ":by_code");
            JsonObject asked = new JsonObject();
            asked.addProperty("type", namespace() + ":by_code"); // Horizon asks this game about its grid (Recipes.craft)
            return asked;
        }
        // shortcut: a mod's recipe of nothing but Minecraft's own items is left out, until those are told from the game's.
        boolean vanilla = Names.vanilla(result.getItem());
        List<JsonElement> each = new ArrayList<>();
        for (Object one : takes) {
            JsonElement written = one == null ? null : ingredient(one);
            if (one != null && written == null) {
                return null; // nothing here is what it asks for
            }
            vanilla &= !(one instanceof ItemStack stack) || Names.vanilla(stack.getItem());
            each.add(written);
        }
        if (vanilla) {
            return null;
        }
        JsonObject out = new JsonObject();
        out.addProperty("category", "misc");
        boolean shaped = kind == ShapedRecipes.class || kind == ShapedOreRecipe.class;
        if (shaped) {
            int width = recipe instanceof ShapedRecipes plain ? plain.recipeWidth
                    : cpw.mods.fml.relauncher.ReflectionHelper.<Integer, ShapedOreRecipe>getPrivateValue(ShapedOreRecipe.class, (ShapedOreRecipe) recipe, "width");
            out.addProperty("type", "minecraft:crafting_shaped");
            Map<JsonElement, Character> letters = new LinkedHashMap<>();
            JsonArray pattern = new JsonArray();
            for (int y = 0; y * width < each.size(); y++) {
                StringBuilder row = new StringBuilder();
                for (int x = 0; x < width; x++) {
                    JsonElement one = each.get(y * width + x);
                    row.append(one == null ? ' ' : (char) letters.computeIfAbsent(one, k -> (char) ('A' + letters.size())));
                }
                pattern.add(new JsonPrimitive(row.toString()));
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
        out.add("result", result(result));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static JsonElement ingredient(Object one) {
        if (one instanceof ItemStack stack) {
            JsonArray ids = ids(List.of(stack));
            return ids.size() == 0 ? null : ids;
        }
        // A dictionary name is the whole of it: whatever a mod of any version adds to that tag will do.
        for (String name : OreDictionary.getOreNames()) {
            if (one == OreDictionary.getOres(name) && !OreDictionary.getOres(name).isEmpty()) {
                return new JsonPrimitive("#" + Ores.tag(name));
            }
        }
        JsonArray ids = ids((Collection<ItemStack>) one);
        return ids.size() == 0 ? null : ids;
    }

    private static JsonArray ids(Collection<ItemStack> stacks) {
        Set<String> ids = new LinkedHashSet<>();
        for (ItemStack stack : stacks) {
            if (Names.empty(stack)) {
                continue;
            }
            if (stack.getMetadata() == OreDictionary.WILDCARD_VALUE) {
                ids.addAll(Names.ids(stack.getItem()).values());
            } else {
                ids.add(Names.id(stack));
            }
        }
        ids.remove("minecraft:air");
        JsonArray out = new JsonArray();
        ids.forEach(id -> out.add(new JsonPrimitive(id)));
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
