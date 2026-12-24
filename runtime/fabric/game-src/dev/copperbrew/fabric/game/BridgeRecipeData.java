package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.Reader;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.Holder;
import net.minecraft.world.item.crafting.Ingredient;

/**
 * Data the mods need that is the mod loader's, not a mod's: on Java the loader supplies it, and
 * Horizon has no loader.
 *
 * <ul>
 *   <li>The shared {@code c:} tags (sticks are {@code #c:rods/wooden}, iron {@code #c:ingots/iron}):
 *       NeoForge and Fabric API ship them. Each is exported as Java resolved it.
 *   <li>Ingredients of a mod's own kind ({@code tconstruct:no_container}): Horizon asks the bridge
 *       which items one matches, while it loads the recipes. The mods' code answers at export,
 *       through {@link Ingredient#CODEC}.
 * </ul>
 */
final class BridgeRecipeData {
    private BridgeRecipeData() {
    }

    /** Where an ingredient names its kind: NeoForge's field, Fabric API's, and a plain type. */
    private static final String[] KIND_FIELDS = {"neoforge:ingredient_type", "fabric:type", "type"};

    /**
     * Every {@code c:} tag of Minecraft's registries, resolved: {@code "item/rods/wooden"} (the
     * tag's file under {@code data/c/tags/}) to its elements' ids.
     */
    static JsonObject commonTags(List<net.minecraft.core.HolderLookup.RegistryLookup<?>> lookups, List<String> warnings) {
        JsonObject out = new JsonObject();
        if (lookups == null) {
            return out;
        }
        for (var lookup : lookups) {
            var registry = lookup.key().identifier();
            if (!"minecraft".equals(registry.getNamespace())) {
                continue;
            }
            try {
                lookup.listTags().forEach(tag -> {
                    var id = tag.key().location();
                    if (!"c".equals(id.getNamespace())) {
                        return;
                    }
                    JsonArray values = new JsonArray();
                    for (Holder<?> holder : tag) {
                        holder.unwrapKey().ifPresent(key -> values.add(key.identifier().toString()));
                    }
                    out.add(registry.getPath() + "/" + id.getPath(), values);
                });
            } catch (RuntimeException e) {
                warnings.add("the c: tags of " + registry + " not read: " + e);
            }
        }
        return out;
    }

    /**
     * Each ingredient of a mod's own kind in the recipes ({@code data/<ns>/recipe/}): its kind,
     * its JSON, the key Horizon's copy of it is known by ({@link #key}) and the items it matches.
     */
    static JsonArray customIngredients(net.minecraft.core.HolderLookup.Provider registries, List<String> warnings) {
        Map<String, JsonObject> found = new TreeMap<>();
        var ops = registries.createSerializationContext(JsonOps.INSTANCE);
        BridgeResources data = new BridgeResources("data");
        for (var entry : data.listResources("recipe", id -> id.getPath().endsWith(".json")).entrySet()) {
            JsonElement json;
            try (Reader reader = entry.getValue().openAsReader()) {
                json = JsonParser.parseReader(reader);
            } catch (Exception e) {
                continue;
            }
            walk(json, true, found, ops, warnings);
        }
        JsonArray out = new JsonArray();
        found.values().forEach(out::add);
        return out;
    }

    /**
     * The crafting table recipes of a mod's own kind (a backpack keeping its contents as it is
     * upgraded): each recipe's id, to its kind. The mods' code matches and makes them
     * ({@link #craft}), asked by Horizon's crafting table.
     */
    static JsonObject craftingRecipes(net.minecraft.core.HolderLookup.Provider registries, java.util.Set<String> namespaces) {
        JsonObject out = new JsonObject();
        var ops = registries.createSerializationContext(JsonOps.INSTANCE);
        var files = net.minecraft.resources.FileToIdConverter.json("recipe");
        for (var entry : new BridgeResources("data").listResources("recipe", id -> id.getPath().endsWith(".json")).entrySet()) {
            try (Reader reader = entry.getValue().openAsReader()) {
                JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
                var kind = net.minecraft.resources.Identifier.parse(json.get("type").getAsString());
                if (!"minecraft".equals(kind.getNamespace())
                        && net.minecraft.world.item.crafting.Recipe.DIRECT_CODEC.parse(ops, json).result().orElse(null)
                                instanceof net.minecraft.world.item.crafting.CraftingRecipe) {
                    out.addProperty(files.fileToId(entry.getKey()).toString(), kind.toString());
                    namespaces.add(kind.getNamespace()); // A library mod's kind: the bridge registers it.
                }
            } catch (Exception e) {
                // Not a recipe the mods' code reads (its mod is absent): Horizon says so itself.
            }
        }
        return out;
    }

    /**
     * The mods' own kinds of crafting recipe that match a grid ({@code width}, {@code height},
     * {@code cells}: SNBT or null): {@code recipes}, each recipe's id to its {@code result} and
     * what {@code remains} in each cell.
     */
    static void craft(BridgeServer server, net.minecraft.world.level.Level level, JsonObject request, JsonObject done) {
        int width = request.get("width").getAsInt();
        int height = request.get("height").getAsInt();
        List<net.minecraft.world.item.ItemStack> cells = new java.util.ArrayList<>();
        for (JsonElement cell : request.getAsJsonArray("cells")) {
            cells.add(BridgePlayer.decode(cell.isJsonNull() ? null : cell.getAsString()));
        }
        // Minecraft hands recipes the grid without its empty edges.
        var placed = net.minecraft.world.item.crafting.CraftingInput.ofPositioned(width, height, cells);
        var input = placed.input();
        JsonObject recipes = new JsonObject();
        for (var holder : server.getRecipeManager().getRecipes()) {
            if (!(holder.value() instanceof net.minecraft.world.item.crafting.CraftingRecipe recipe)
                    || "minecraft".equals(net.minecraft.core.registries.BuiltInRegistries.RECIPE_SERIALIZER.getKey(recipe.getSerializer()).getNamespace())) {
                continue;
            }
            String id = holder.id().identifier().toString();
            try {
                if (!recipe.matches(input, level)) {
                    continue;
                }
                JsonObject made = new JsonObject();
                made.add("result", stack(recipe.assemble(input)));
                JsonElement[] left = new JsonElement[width * height];
                var remains = recipe.getRemainingItems(input);
                for (int i = 0; i < remains.size(); i++) {
                    left[(placed.top() + i / input.width()) * width + placed.left() + i % input.width()] = stack(remains.get(i));
                }
                JsonArray list = new JsonArray();
                for (JsonElement stack : left) {
                    list.add(stack);
                }
                made.add("remains", list);
                recipes.add(id, made);
            } catch (RuntimeException | LinkageError e) {
                System.err.println("Copperbrew: recipe " + id + " failed: " + e);
            }
        }
        done.add("recipes", recipes);
    }

    /** A stack as the bridge reads it with no game at hand: its NBT, each value with its kind. */
    private static JsonElement stack(net.minecraft.world.item.ItemStack stack) {
        String snbt = BridgePlayer.encode(stack);
        try {
            return snbt == null ? com.google.gson.JsonNull.INSTANCE : typed(net.minecraft.nbt.TagParser.parseCompoundFully(snbt));
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code [NBT type number, value]}. */
    private static JsonArray typed(net.minecraft.nbt.Tag tag) {
        JsonArray out = new JsonArray();
        out.add(tag.getId());
        switch (tag) {
            case net.minecraft.nbt.CompoundTag map -> {
                JsonObject fields = new JsonObject();
                map.keySet().forEach(k -> fields.add(k, typed(map.get(k))));
                out.add(fields);
            }
            case net.minecraft.nbt.CollectionTag list -> {
                JsonArray values = new JsonArray();
                list.forEach(v -> values.add(typed(v)));
                out.add(values);
            }
            case net.minecraft.nbt.NumericTag number -> out.add(number.box());
            default -> out.add(tag.asString().orElse(""));
        }
        return out;
    }

    private static void walk(JsonElement json, boolean top, Map<String, JsonObject> found,
            com.mojang.serialization.DynamicOps<JsonElement> ops, List<String> warnings) {
        if (json.isJsonArray()) {
            json.getAsJsonArray().forEach(e -> walk(e, false, found, ops, warnings));
            return;
        }
        if (!json.isJsonObject()) {
            return;
        }
        JsonObject object = json.getAsJsonObject();
        String kind = null;
        for (String field : KIND_FIELDS) {
            if (!top && object.has(field) && object.get(field).isJsonPrimitive()) {
                kind = object.get(field).getAsString();
                break;
            }
        }
        if (kind != null && kind.contains(":") && !kind.startsWith("minecraft:")) {
            String key = key(kind, object);
            if (!found.containsKey(key)) {
                var result = Ingredient.CODEC.parse(ops, object).result();
                if (result.isPresent()) {
                    JsonArray items = new JsonArray();
                    try {
                        result.get().items().forEach(h -> h.unwrapKey().ifPresent(k -> items.add(k.identifier().toString())));
                    } catch (RuntimeException e) {
                        warnings.add("the items of ingredient " + kind + " not listed: " + e);
                    }
                    JsonObject entry = new JsonObject();
                    entry.addProperty("kind", kind);
                    entry.addProperty("key", key);
                    entry.add("json", object);
                    entry.add("items", items);
                    found.put(key, entry);
                    return;
                }
            } else {
                return;
            }
        }
        for (var e : object.entrySet()) {
            walk(e.getValue(), false, found, ops, warnings);
        }
    }

    /**
     * The key an ingredient is known by on both sides: its kind, then its fields but the kind's,
     * keys sorted, booleans as 1 and 0 and whole numbers without a fraction (Horizon reads JSON
     * into NBT, where {@code true} is the byte 1 and {@code 2.0} an integer).
     */
    static String key(String kind, JsonObject object) {
        StringBuilder out = new StringBuilder(kind).append('|');
        JsonObject rest = object.deepCopy();
        for (String field : KIND_FIELDS) {
            rest.remove(field);
        }
        canonical(rest, out);
        return out.toString();
    }

    private static void canonical(JsonElement json, StringBuilder out) {
        if (json == null || json.isJsonNull()) {
            out.append("null");
        } else if (json.isJsonObject()) {
            out.append('{');
            boolean first = true;
            for (var e : new TreeMap<>(json.getAsJsonObject().asMap()).entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                out.append(new com.google.gson.JsonPrimitive(e.getKey())).append(':');
                canonical(e.getValue(), out);
            }
            out.append('}');
        } else if (json.isJsonArray()) {
            out.append('[');
            boolean first = true;
            for (var e : json.getAsJsonArray()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                canonical(e, out);
            }
            out.append(']');
        } else {
            var p = json.getAsJsonPrimitive();
            if (p.isBoolean()) {
                out.append(p.getAsBoolean() ? "1" : "0");
            } else if (p.isNumber()) {
                double d = p.getAsDouble();
                if (d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 9.0e18) {
                    out.append((long) d);
                } else {
                    out.append(d);
                }
            } else {
                out.append(p);
            }
        }
    }

    /**
     * The mod loader's own model files ({@code assets/neoforge/models/}, such as
     * {@code neoforge:item/default}, the parent of many mods' item models): on Java they come with
     * the loader. Name ({@code neoforge:item/default}) to the file's JSON.
     */
    static JsonObject loaderModels(List<String> warnings) {
        JsonObject out = new JsonObject();
        BridgeResources assets = new BridgeResources("assets");
        for (var entry : assets.listResources("models", id -> id.getPath().endsWith(".json")).entrySet()) {
            var id = entry.getKey();
            if (!LOADER_NAMESPACES.contains(id.getNamespace())) {
                continue;
            }
            try (Reader reader = entry.getValue().openAsReader()) {
                String path = id.getPath().substring("models/".length(), id.getPath().length() - ".json".length());
                out.add(id.getNamespace() + ":" + path, JsonParser.parseReader(reader));
            } catch (Exception e) {
                warnings.add("the loader's model " + id + " not read: " + e);
            }
        }
        return out;
    }

    /** The mod loaders' own namespaces. */
    private static final java.util.Set<String> LOADER_NAMESPACES = java.util.Set.of("neoforge", "fabric");
}
