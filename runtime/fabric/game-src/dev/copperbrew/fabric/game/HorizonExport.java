package dev.copperbrew.fabric.game;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.core.BlockPos;

/**
 * Writes what the mods registered in Minecraft's built-in registries as Horizon content
 * declarations ({@code data/<ns>/horizon/block/*.json}, {@code item/}, {@code creative_tab/}),
 * read from the live Java objects after the entrypoints ran and the registries froze.
 *
 * <p>Each mod block is declared on the vanilla block whose behaviour class is nearest in the
 * mod block's class hierarchy and whose state properties match exactly ({@code template}); if
 * none matches, on {@code minecraft:stone} with the mod's properties declared. Every value Horizon
 * takes is read from the block: hardness, resistance, light per state, sounds (as a vanilla block
 * with the same {@code SoundType}), map colour, occlusion, render shape, push reaction, and the
 * outline and collision shape of every state. Items are declared on the vanilla item of the
 * nearest class, with every data component that differs written by its own codec, so the
 * declaration carries exactly what the mod set. Runs inside the game class loader, so it uses
 * Minecraft's classes directly.
 */
public final class HorizonExport {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /** Encodes values with every registry the mods' data defines (damage types, banner patterns...). */
    private final RegistryOps<JsonElement> ops;
    private final Map<Class<?>, List<Block>> vanillaBlocks = new HashMap<>();
    private final Map<Class<?>, List<Item>> vanillaItems = new HashMap<>();
    private final Map<SoundType, Block> soundBlocks = new IdentityHashMap<>();
    private final Map<String, String> translations = new HashMap<>();
    private final List<String> warnings = new ArrayList<>();
    private final Set<String> namespaces = new TreeSet<>();
    private final Set<String> modComponents = new TreeSet<>();

    private HorizonExport() {
        ops = bindComponents(warnings).createSerializationContext(JsonOps.INSTANCE);
        for (Block block : BuiltInRegistries.BLOCK) {
            Identifier id = BuiltInRegistries.BLOCK.getKey(block);
            if (!id.getNamespace().equals("minecraft")) {
                continue;
            }
            vanillaBlocks.computeIfAbsent(block.getClass(), c -> new ArrayList<>()).add(block);
            soundBlocks.putIfAbsent(block.defaultBlockState().getSoundType(), block);
        }
        for (Item item : BuiltInRegistries.ITEM) {
            Identifier id = BuiltInRegistries.ITEM.getKey(item);
            if (id.getNamespace().equals("minecraft") && item != Items.AIR) {
                vanillaItems.computeIfAbsent(item.getClass(), c -> new ArrayList<>()).add(item);
            }
        }
    }

    /**
     * Binds every item's data components, as a world's data load does ({@code WorldLoader}, then
     * {@code ReloadableServerResources}): the tags in Minecraft's and the mods' data are read for
     * the built-in registries, the data-defined registries (trim materials, enchantments, biomes...)
     * are loaded from that data with Minecraft's {@code RegistryDataLoader}, the tags are bound, and
     * then {@code DATA_COMPONENT_INITIALIZERS} run against the whole lookup. Item properties set by
     * vanilla and the mods are initialisers that run then; before it, {@code Item.components()}
     * throws.
     */
    @SuppressWarnings("deprecation")
    static synchronized net.minecraft.core.HolderLookup.Provider bindComponents(List<String> warnings) {
        if (bound != null) {
            return bound;
        }
        RegistryAccess.Frozen builtIn = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        BridgeResources data = new BridgeResources("data");
        var tags = net.minecraft.tags.TagLoader.loadTagsForExistingRegistries(data, builtIn);
        net.minecraft.core.HolderLookup.Provider lookup;
        try {
            var lookups = net.minecraft.tags.TagLoader.buildUpdatedLookups(builtIn, tags);
            RegistryAccess.Frozen world = load(data, lookups, worldRegistryList(), warnings);
            worldRegistries = world;
            dataLookups = java.util.stream.Stream.concat(lookups.stream(), world.listRegistries()).toList();
            lookup = net.minecraft.core.HolderLookup.Provider.create(
                    java.util.stream.Stream.concat(builtIn.listRegistries(), world.listRegistries()));
            // The reloadable data registries too (block transformers...), which items' components name.
            try {
                RegistryAccess.Frozen reloadable = load(data,
                        java.util.stream.Stream.concat(lookups.stream(), world.listRegistries()).toList(),
                        net.minecraft.resources.RegistryDataLoader.RELOADABLE_REGISTRIES, warnings);
                lookup = net.minecraft.core.HolderLookup.Provider.create(java.util.stream.Stream.of(
                        builtIn.listRegistries(), world.listRegistries(), reloadable.listRegistries()).flatMap(x -> x));
            } catch (RuntimeException | LinkageError e) {
                warnings.add("reloadable data registries not loaded: " + e);
            }
            registries = new RegistryAccess.ImmutableRegistryAccess(
                    java.util.stream.Stream.concat(builtIn.registries(), world.registries())).freeze();
        } catch (RuntimeException | LinkageError e) {
            e.printStackTrace();
            warnings.add("data registries not loaded from the packs (" + e + "); using vanilla's code-defined ones");
            net.minecraft.core.HolderLookup.Provider vanilla = net.minecraft.data.registries.VanillaRegistries.createWorldLookup();
            lookup = net.minecraft.core.HolderLookup.Provider.create(java.util.stream.Stream.concat(
                    builtIn.listRegistries(), vanilla.listRegistryKeys().map(k -> vanilla.lookupOrThrow(k))
                            .filter(r -> builtIn.lookup(r.key()).isEmpty())));
        }
        tags.forEach(net.minecraft.core.Registry.PendingTags::apply);
        if (!Items.STICK.builtInRegistryHolder().areComponentsBound()) {
            for (var pending : BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(lookup)) {
                pending.apply();
            }
        }
        bound = lookup;
        return lookup;
    }

    /** What stands in for a broken file that others may name: one that does nothing. */
    private static final java.util.Map<String, String> NOTHING = java.util.Map.of(
            "recipe", "{\"type\":\"minecraft:stonecutting\",\"ingredient\":\"minecraft:barrier\",\"result\":{\"id\":\"minecraft:barrier\"}}",
            "advancement", "{\"criteria\":{\"never\":{\"trigger\":\"minecraft:impossible\"}}}",
            "enchantment", "{\"description\":\"\",\"supported_items\":[],\"weight\":1,\"max_level\":1,\"anvil_cost\":0,\"slots\":[],"
                    + "\"min_cost\":{\"base\":0,\"per_level_above_first\":0},\"max_cost\":{\"base\":0,\"per_level_above_first\":0}}",
            "loot_table", "{}",
            "predicate", "{\"type\":\"minecraft:any_of\",\"terms\":[]}",
            "item_modifier", "{\"type\":\"minecraft:sequence\",\"functions\":[]}",
            "worldgen/feature", "{\"type\":\"minecraft:no_op\"}",
            "worldgen/placed_feature", "{\"feature\":{\"type\":\"minecraft:no_op\"},\"placement\":[]}",
            "worldgen/template_pool", "{\"fallback\":\"minecraft:empty\",\"elements\":[]}",
            "worldgen/processor_list", "{\"processors\":[]}");
    private static final java.util.regex.Pattern BROKEN = java.util.regex.Pattern
            .compile("(?m)^\\s*([a-z0-9_.-]+:[a-z0-9_./-]+?)/([a-z0-9_.-]+:[a-z0-9_./-]+): (.*)$");
    private static final java.util.regex.Pattern NAMED = java.util.regex.Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");

    private static RegistryAccess.Frozen load(BridgeResources data, List<net.minecraft.core.HolderLookup.RegistryLookup<?>> lookups,
            List<net.minecraft.resources.RegistryDataLoader.RegistryData<?>> registries, List<String> warnings) {
        return patiently(data, warnings, () -> net.minecraft.resources.RegistryDataLoader.load(data, lookups, registries, Runnable::run));
    }

    /**
     * Minecraft's own loading of data, but a file that cannot be read is left out, with a warning,
     * rather than taking every other mod's with it: the next one below is used, else nothing.
     */
    private static <T> T patiently(BridgeResources data, List<String> warnings,
            java.util.function.Supplier<java.util.concurrent.CompletableFuture<T>> loading) {
        for (int round = 0;; round++) {
            try {
                return loading.get().join();
            } catch (RuntimeException e) {
                if (round == 9 || !leaveOut(e, data, warnings)) {
                    throw e;
                }
            }
        }
    }

    private static boolean leaveOut(Throwable e, BridgeResources data, List<String> warnings) {
        while (e != null && !(e instanceof net.minecraft.ReportedException)) {
            e = e.getCause();
        }
        if (e == null) {
            return false;
        }
        String report = ((net.minecraft.ReportedException) e).getReport().getDetails();
        boolean some = false;
        for (var m = BROKEN.matcher(report); m.find();) {
            if (m.group(1).equals("minecraft:root")) {
                // Named by others, but there is no such thing.
                String registry = m.group(2);
                int list = m.group(3).indexOf(": [");
                for (var id = NAMED.matcher(list < 0 ? "" : m.group(3).substring(list)); id.find();) {
                    some |= data.leaveOut(file(registry, id.group()), NOTHING.get(path(registry)), warnings, "missing");
                }
            } else {
                some |= data.leaveOut(file(m.group(1), m.group(2)), NOTHING.get(path(m.group(1))), warnings, m.group(3));
            }
        }
        return some;
    }

    private static String path(String id) {
        return id.substring(id.indexOf(':') + 1);
    }

    private static Identifier file(String registry, String id) {
        String folder = net.minecraft.core.registries.Registries.elementsDirPath(net.minecraft.resources.ResourceKey.createRegistryKey(Identifier.parse(registry)));
        return Identifier.parse(id).withPath(p -> folder + "/" + p + ".json");
    }

    /** Minecraft's data-defined registries and the mods' own: NeoForge puts those in Minecraft's list, Fabric API keeps a list. */
    @SuppressWarnings("unchecked")
    private static List<net.minecraft.resources.RegistryDataLoader.RegistryData<?>> worldRegistryList() {
        try {
            return (List<net.minecraft.resources.RegistryDataLoader.RegistryData<?>>) Class
                    .forName("net.fabricmc.fabric.api.event.registry.DynamicRegistries").getMethod("getWorldRegistries").invoke(null);
        } catch (ReflectiveOperationException e) {
            return net.minecraft.resources.RegistryDataLoader.WORLD_REGISTRIES;
        }
    }

    /**
     * Vanilla's dimensions whose biome layout is not vanilla's once the mods have loaded (a library's
     * code changes the list, not a file Horizon could read): the whole layout, as a dimension's
     * file writes it.
     */
    private JsonObject biomeLayouts() {
        JsonObject out = new JsonObject();
        try {
            var lists = registries().lookupOrThrow(net.minecraft.core.registries.Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST);
            var ops = registries().createSerializationContext(com.mojang.serialization.JsonOps.INSTANCE);
            for (var preset : net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList.knownPresets().entrySet()) {
                Identifier id = preset.getKey().id();
                var list = lists.get(net.minecraft.resources.ResourceKey.create(
                        net.minecraft.core.registries.Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST, id));
                if (list.isEmpty()) {
                    continue;
                }
                var layout = list.get().value().parameters();
                var now = layout.values().stream().map(p -> p.mapSecond(b -> b.unwrapKey().orElseThrow())).toList();
                if (!now.equals(preset.getValue().values())) {
                    out.add(id.toString(), net.minecraft.world.level.biome.MultiNoiseBiomeSource.CODEC.codec()
                            .encodeStart(ops, net.minecraft.world.level.biome.MultiNoiseBiomeSource.createFromList(layout)).getOrThrow());
                }
            }
        } catch (RuntimeException e) {
            warnings.add("the mods' biome layouts not read: " + e);
        }
        return out;
    }

    /** Vanilla's own layout of the overworld, which old mods' biomes get a place in. */
    private static JsonArray vanillaLayout() {
        JsonArray out = new JsonArray();
        for (var preset : net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList.knownPresets().entrySet()) {
            if (preset.getKey().id().toString().equals("minecraft:overworld")) {
                for (var point : preset.getValue().values()) {
                    JsonObject one = new JsonObject();
                    one.add("parameters", net.minecraft.world.level.biome.Climate.ParameterPoint.CODEC
                            .encodeStart(com.mojang.serialization.JsonOps.INSTANCE, point.getFirst()).getOrThrow());
                    one.addProperty("biome", point.getSecond().identifier().toString());
                    out.add(one);
                }
            }
        }
        return out;
    }

    /**
     * The biome regions mods registered with TerraBlender, when it is installed: each region's
     * climate points, collected by running the region's own {@code addBiomes}, for Horizon's
     * {@code declare_biome_region}. TerraBlender's default regions (vanilla's layout) are left out:
     * Horizon keeps vanilla's layout as a region of its own. A point naming TerraBlender's deferred
     * placeholder ("vanilla's biome here") is left out with a warning.
     */
    private JsonArray biomeRegions() {
        JsonArray out = new JsonArray();
        ClassLoader loader = HorizonExport.class.getClassLoader();
        Class<?> regions;
        Class<?> regionType;
        Class<?> region;
        try {
            regions = Class.forName("terrablender.api.Regions", true, loader);
            regionType = Class.forName("terrablender.api.RegionType", true, loader);
            region = Class.forName("terrablender.api.Region", true, loader);
        } catch (ClassNotFoundException e) {
            return out;
        }
        try {
            var biomes = registries().lookupOrThrow(net.minecraft.core.registries.Registries.BIOME);
            Object placeholder = region.getField("DEFERRED_PLACEHOLDER").get(null);
            for (Object type : regionType.getEnumConstants()) {
                String dimension = switch (((Enum<?>) type).name()) {
                    case "OVERWORLD" -> "minecraft:overworld";
                    case "NETHER" -> "minecraft:nether";
                    default -> null;
                };
                if (dimension == null) {
                    continue;
                }
                for (Object r : (java.util.List<?>) regions.getMethod("get", regionType).invoke(null, type)) {
                    Identifier name = (Identifier) region.getMethod("getName").invoke(r);
                    if (name.getNamespace().equals("minecraft") || name.getNamespace().equals("terrablender")) {
                        continue;
                    }
                    JsonArray points = new JsonArray();
                    int[] deferred = {0};
                    java.util.function.Consumer<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint,
                            net.minecraft.resources.ResourceKey<net.minecraft.world.level.biome.Biome>>> collect = pair -> {
                        if (pair.getSecond() == placeholder) {
                            deferred[0]++;
                            return;
                        }
                        var point = pair.getFirst();
                        JsonObject p = new JsonObject();
                        p.addProperty("biome", pair.getSecond().identifier().toString());
                        p.add("temperature", interval(point.temperature()));
                        p.add("humidity", interval(point.humidity()));
                        p.add("continentalness", interval(point.continentalness()));
                        p.add("erosion", interval(point.erosion()));
                        p.add("depth", interval(point.depth()));
                        p.add("weirdness", interval(point.weirdness()));
                        p.addProperty("offset", net.minecraft.world.level.biome.Climate.unquantizeCoord(point.offset()));
                        points.add(p);
                    };
                    region.getMethod("addBiomes", net.minecraft.core.Registry.class, java.util.function.Consumer.class)
                            .invoke(r, biomes, collect);
                    if (deferred[0] > 0) {
                        warnings.add("biome region " + name + ": " + deferred[0]
                                + " climate points defer to vanilla's biome and are left out");
                    }
                    JsonObject o = new JsonObject();
                    o.addProperty("id", name.toString());
                    o.addProperty("dimension", dimension);
                    o.addProperty("weight", (int) region.getMethod("getWeight").invoke(r));
                    o.add("points", points);
                    out.add(o);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            warnings.add("TerraBlender's biome regions not read: " + (e.getCause() != null ? e.getCause() : e));
        }
        return out;
    }

    /**
     * The mods' blocks' tint sources, as Minecraft's block colour table holds them once the mods
     * have registered theirs (built as the client builds it, which fires the loaders' and mods'
     * colour registration). Vanilla's kinds are named for Horizon to evaluate itself; a mod's own
     * source is given as the colour it answers without a world, with a warning.
     */
    private static boolean fluidDrawn(BlockState state) {
        try {
            return state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock && BridgeFluids.look(state.getFluidState()) != null;
        } catch (RuntimeException | LinkageError e) {
            return false; // told where its model is made
        }
    }

    private JsonObject blockTints() {
        JsonObject out = new JsonObject();
        net.minecraft.client.color.block.BlockColors colors;
        try {
            colors = net.minecraft.client.color.block.BlockColors.createDefault();
        } catch (Throwable e) {
            warnings.add("block colours not read: " + e);
            return out;
        }
        java.util.Map<Class<?>, String> kinds = new java.util.HashMap<>();
        kinds.put(net.minecraft.client.color.block.BlockTintSources.doubleTallGrass().getClass(), "DoubleTallGrass");
        kinds.put(net.minecraft.client.color.block.BlockTintSources.grass().getClass(), "Grass");
        kinds.put(net.minecraft.client.color.block.BlockTintSources.grassBlock().getClass(), "GrassBlock");
        kinds.put(net.minecraft.client.color.block.BlockTintSources.sugarCane().getClass(), "SugarCane");
        kinds.put(net.minecraft.client.color.block.BlockTintSources.foliage().getClass(), "Foliage");
        kinds.put(net.minecraft.client.color.block.BlockTintSources.dryFoliage().getClass(), "DryFoliage");
        kinds.put(net.minecraft.client.color.block.BlockTintSources.water().getClass(), "Water");
        kinds.put(net.minecraft.client.color.block.BlockTintSources.waterParticles().getClass(), "WaterParticles");
        kinds.put(net.minecraft.client.color.block.BlockTintSources.redstone().getClass(), "Redstone");
        kinds.put(net.minecraft.client.color.block.BlockTintSources.stem().getClass(), "Stem");
        BridgeClientReload.runOnce(); // mods read their colours from pictures of theirs
        Class<?> constant = net.minecraft.client.color.block.BlockTintSources.constant(0).getClass();
        Class<?> split = net.minecraft.client.color.block.BlockTintSources.constant(0, 0).getClass();
        for (Block block : BuiltInRegistries.BLOCK) {
            Identifier id = BuiltInRegistries.BLOCK.getKey(block);
            if (id.getNamespace().equals("minecraft")) {
                continue;
            }
            BlockState state = block.defaultBlockState();
            java.util.List<net.minecraft.client.color.block.BlockTintSource> sources = colors.getTintSources(state);
            if (fluidDrawn(state)) {
                JsonObject layer = new JsonObject();
                layer.addProperty("constant", BridgeFluids.look(state.getFluidState()).tint());
                JsonArray layers = new JsonArray();
                layers.add(layer);
                out.add(id.toString(), layers);
                continue;
            }
            if (sources == null || sources.isEmpty()) {
                continue;
            }
            JsonArray layers = new JsonArray();
            for (var source : sources) {
                JsonObject layer = new JsonObject();
                String kind = source == null ? null : kinds.get(source.getClass());
                if (kind != null) {
                    layer.addProperty("vanilla", kind);
                } else if (source != null && source.getClass() == split) {
                    JsonArray both = new JsonArray();
                    for (java.lang.reflect.Field f : split.getDeclaredFields()) {
                        if (f.getType() == int.class) {
                            try {
                                f.setAccessible(true);
                                both.add(f.getInt(source));
                            } catch (ReflectiveOperationException | RuntimeException e) {
                                // left as the colour without a world below
                            }
                        }
                    }
                    if (both.size() == 2) {
                        layer.add("split", both);
                    } else {
                        layer.addProperty("constant", source.color(state));
                    }
                } else if (source != null && source.getClass() == constant) {
                    layer.addProperty("constant", source.color(state));
                } else if (source != null) {
                    probeTint(id, state, source, layer);
                } else {
                    layer.addProperty("constant", -1);
                }
                layers.add(layer);
            }
            out.add(id.toString(), layers);
        }
        return out;
    }

    /**
     * A tint source of the mod's own, read by what it does: it colours a block in a probe world
     * where each of vanilla's biome colours (grass, foliage, dry foliage, water) reads as its own
     * marker, twice with different markers. A source that answers a marker is that biome colour
     * (as a source asking for the average grass colour is vanilla's grass tint); one that answers
     * the same colour both times is a fixed colour (split from its colour without a world when
     * the two differ). Anything else is given as its colour without a world, with a warning.
     */
    private void probeTint(Identifier id, BlockState state, net.minecraft.client.color.block.BlockTintSource source, JsonObject layer) {
        String[] kinds = {"Grass", "Foliage", "DryFoliage", "Water"};
        net.minecraft.world.level.ColorResolver[] resolvers = {
            net.minecraft.client.renderer.BiomeColors.GRASS_COLOR_RESOLVER,
            net.minecraft.client.renderer.BiomeColors.FOLIAGE_COLOR_RESOLVER,
            net.minecraft.client.renderer.BiomeColors.DRY_FOLIAGE_COLOR_RESOLVER,
            net.minecraft.client.renderer.BiomeColors.WATER_COLOR_RESOLVER,
        };
        int[][] markers = {{0xFF102030, 0xFF405060, 0xFF708090, 0xFFA0B0C0}, {0xFF112233, 0xFF445566, 0xFF778899, 0xFFAABBCC}};
        int[] answers = new int[2];
        int hand;
        try {
            hand = source.color(state);
            for (int round = 0; round < 2; round++) {
                int[] marker = markers[round];
                var probe = (net.minecraft.client.renderer.block.BlockAndTintGetter) java.lang.reflect.Proxy.newProxyInstance(
                        HorizonExport.class.getClassLoader(),
                        new Class<?>[] {net.minecraft.client.renderer.block.BlockAndTintGetter.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("getBlockTint")) {
                                for (int i = 0; i < resolvers.length; i++) {
                                    if (args[1] == resolvers[i]) {
                                        return marker[i];
                                    }
                                }
                                return marker[0];
                            }
                            if (method.getName().equals("getBlockState")) {
                                return state;
                            }
                            if (method.isDefault()) {
                                return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
                            }
                            Class<?> type = method.getReturnType();
                            if (type == int.class) return 0;
                            if (type == boolean.class) return false;
                            if (type == float.class) return 0f;
                            if (type == long.class) return 0L;
                            if (type == double.class) return 0d;
                            return null;
                        });
                answers[round] = source.colorInWorld(state, probe, net.minecraft.core.BlockPos.ZERO);
            }
        } catch (Throwable e) {
            warnings.add("block " + id + ": tint source " + source.getClass().getName() + " could not be read (" + e
                    + "); left untinted");
            layer.addProperty("constant", -1);
            return;
        }
        for (int i = 0; i < kinds.length; i++) {
            if (answers[0] == markers[0][i] && answers[1] == markers[1][i]) {
                layer.addProperty("vanilla", kinds[i]);
                return;
            }
        }
        if (answers[0] == answers[1]) {
            if (answers[0] == hand) {
                layer.addProperty("constant", hand);
            } else {
                JsonArray both = new JsonArray();
                both.add(hand);
                both.add(answers[0]);
                layer.add("split", both);
            }
            return;
        }
        warnings.add("block " + id + ": tint source " + source.getClass().getName()
                + " mixes biome colours in its own way; its colour without a world is used");
        layer.addProperty("constant", hand);
    }

    private static JsonArray interval(net.minecraft.world.level.biome.Climate.Parameter parameter) {
        JsonArray a = new JsonArray();
        a.add(net.minecraft.world.level.biome.Climate.unquantizeCoord(parameter.min()));
        a.add(net.minecraft.world.level.biome.Climate.unquantizeCoord(parameter.max()));
        return a;
    }

    private static net.minecraft.core.HolderLookup.Provider bound;

    /** The data-defined registries read from the mods' packs (biomes, features...), once bound. */
    private static RegistryAccess.Frozen worldRegistries;

    /** The built-in registries with their tags and the data-defined ones, for loading more data. */
    private static List<net.minecraft.core.HolderLookup.RegistryLookup<?>> dataLookups;

    private static RegistryAccess.Frozen dimensions;

    /**
     * The level stems (dimensions) in vanilla's and the mods' data, loaded as a server loads them
     * ({@code RegistryDataLoader.DIMENSION_REGISTRIES}), on first use.
     */
    static synchronized net.minecraft.core.Registry<net.minecraft.world.level.dimension.LevelStem> levelStems() {
        if (dimensions == null) {
            List<String> warnings = new ArrayList<>();
            bindComponents(warnings);
            dimensions = load(new BridgeResources("data"), dataLookups,
                    net.minecraft.resources.RegistryDataLoader.DIMENSION_REGISTRIES, warnings);
            warnings.forEach(w -> System.err.println("Copperbrew: " + w));
        }
        return dimensions.lookupOrThrow(net.minecraft.core.registries.Registries.LEVEL_STEM);
    }

    /** Every registry and the dimensions, as a running server has them. */
    static synchronized RegistryAccess.Frozen withDimensions() {
        var stems = levelStems();
        return new RegistryAccess.ImmutableRegistryAccess(java.util.stream.Stream.concat(registries().registries()
                .map(r -> r.value()).filter(r -> !r.key().equals(stems.key())), java.util.stream.Stream.of(stems)).toList()).freeze();
    }

    /** Every registry loaded from the data, built-in and data-defined, once bound. */
    static synchronized RegistryAccess.Frozen dataRegistries() {
        bindComponents(new ArrayList<>());
        return registries;
    }

    private static net.minecraft.server.ReloadableServerRegistries.Holder loot;

    /**
     * The reloadable registries (loot tables, predicates, item modifiers) from the mods' and
     * vanilla's data, loaded as a server loads them, on first use.
     */
    static synchronized net.minecraft.server.ReloadableServerRegistries.Holder lootRegistries() {
        if (loot == null) {
            var layers = net.minecraft.server.RegistryLayer.createRegistryAccess();
            if (worldRegistries != null) {
                layers = layers.replaceFrom(net.minecraft.server.RegistryLayer.WORLD, worldRegistries);
            }
            var under = layers;
            BridgeResources data = new BridgeResources("data");
            var result = patiently(data, new ArrayList<>(), () -> net.minecraft.server.ReloadableServerRegistries
                    .reload(under, List.of(), data, Runnable::run));
            loot = new net.minecraft.server.ReloadableServerRegistries.Holder(result.lookupWithUpdatedTags());
        }
        return loot;
    }
    private static RegistryAccess.Frozen registries;

    private static Object serverResources;

    /**
     * The world's data as a server loads it ({@code ReloadableServerResources}: loot tables,
     * recipes, advancements, functions, and the loaders' own, such as NeoForge's loot modifiers);
     * null if it could not be loaded.
     */
    static synchronized Object serverResources() {
        if (serverResources == null) {
            try {
                bindComponents(new ArrayList<>());
                var layers = net.minecraft.server.RegistryLayer.createRegistryAccess();
                if (worldRegistries != null) {
                    layers = layers.replaceFrom(net.minecraft.server.RegistryLayer.WORLD, worldRegistries);
                }
                BridgeResources data = new BridgeResources("data");
                var under = layers;
                var managers = patiently(data, new ArrayList<>(), () -> java.util.concurrent.CompletableFuture.completedFuture(Queued.run(later -> net.minecraft.server.ReloadableServerResources.loadResources(data.serverData(), under, List.of(),
                        net.minecraft.world.flag.FeatureFlags.REGISTRY.allFlags(),
                        net.minecraft.commands.Commands.CommandSelection.DEDICATED,
                        net.minecraft.server.permissions.LevelBasedPermissionSet.GAMEMASTER,
                        later, later))));
                // As MinecraftServer's constructor does: what each station's slots take.
                managers.getRecipeManager().finalizeRecipeLoading(net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS);
                // MinecraftServer.ReloadableResources: private in vanilla, public in NeoForge.
                var made = Class.forName("net.minecraft.server.MinecraftServer$ReloadableResources")
                        .getDeclaredConstructor(net.minecraft.server.packs.resources.CloseableResourceManager.class,
                                net.minecraft.server.ReloadableServerResources.class);
                made.setAccessible(true);
                serverResources = made.newInstance(data, managers);
            } catch (RuntimeException | LinkageError | ReflectiveOperationException e) {
                System.err.println("Copperbrew: the world's data did not load as a server's: " + e);
                e.printStackTrace();
                return null;
            }
        }
        return serverResources;
    }

    /**
     * The game's registries as a world sees them: the built-in ones and those loaded from the data
     * (configured features, biomes, trim materials...); the built-in ones alone if those failed.
     */
    static synchronized RegistryAccess.Frozen registries() {
        bindComponents(new ArrayList<>());
        return registries != null ? registries : RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
    }

    /** Writes the export to {@code path}; returns a one-line summary for the start report. */
    public static String write(String path) throws IOException {
        // Mods fill their creative tabs by their world settings, which a world would have loaded.
        BridgeServer.loadServerConfigs(java.nio.file.Files.createTempDirectory("copperbrew"));
        HorizonExport export = new HorizonExport();
        JsonObject root = export.build();
        Files.writeString(Path.of(path), GSON.toJson(root), StandardCharsets.UTF_8);
        return String.format("%d blocks, %d items, %d creative tabs, %d warnings",
                root.getAsJsonArray("blocks").size(), root.getAsJsonArray("items").size(),
                root.getAsJsonArray("creative_tabs").size(), export.warnings.size());
    }

    private JsonObject build() {
        JsonArray blocks = new JsonArray();
        Set<Item> blockItems = new LinkedHashSet<>();
        for (Block block : BuiltInRegistries.BLOCK) {
            Identifier id = BuiltInRegistries.BLOCK.getKey(block);
            if (id.getNamespace().equals("minecraft")) {
                continue;
            }
            namespaces.add(id.getNamespace());
            try {
                blocks.add(block(id, block, blockItems));
            } catch (RuntimeException e) {
                warnings.add("block " + id + " left out: " + e);
            }
        }
        JsonArray items = new JsonArray();
        for (Item item : BuiltInRegistries.ITEM) {
            Identifier id = BuiltInRegistries.ITEM.getKey(item);
            if (id.getNamespace().equals("minecraft") || blockItems.contains(item)) {
                continue;
            }
            namespaces.add(id.getNamespace());
            try {
                items.add(item(id, item));
            } catch (RuntimeException e) {
                warnings.add("item " + id + " left out: " + e);
            }
        }
        // What each item does by its own code, which Horizon asks the bridge for.
        JsonObject itemActions = new JsonObject();
        for (Item item : BuiltInRegistries.ITEM) {
            Identifier id = BuiltInRegistries.ITEM.getKey(item);
            if (id.getNamespace().equals("minecraft")) {
                continue;
            }
            try {
                // A block that is not just like its template chooses its own state where it is placed.
                Block placed = item instanceof BlockItem bi ? bi.getBlock() : null;
                JsonObject actions = BridgeItems.export(item, placed != null
                        && !sameBehaviour(placed, template(placed, sortedProperties(placed))));
                if (actions != null) {
                    itemActions.add(id.toString(), actions);
                }
            } catch (RuntimeException | LinkageError e) {
                warnings.add("item " + id + ": what it does was not read: " + e);
            }
        }
        loadTranslations();
        JsonArray tabs = new JsonArray();
        for (CreativeModeTab tab : BuiltInRegistries.CREATIVE_MODE_TAB) {
            Identifier id = BuiltInRegistries.CREATIVE_MODE_TAB.getKey(tab);
            if (id == null || id.getNamespace().equals("minecraft")) {
                continue;
            }
            try {
                JsonObject t = tab(id, tab);
                if (t != null) {
                    tabs.add(t);
                }
            } catch (RuntimeException | LinkageError e) {
                warnings.add("creative tab " + id + " left out: " + e);
            }
        }
        JsonObject root = new JsonObject();
        root.add("item_actions", itemActions);
        root.addProperty("minecraft", "26.3");
        try {
            root.add("crafting_recipes", BridgeRecipeData.craftingRecipes(registries(), namespaces));
        } catch (RuntimeException | LinkageError e) {
            warnings.add("the mods' own kinds of crafting recipe not read: " + e);
        }
        JsonArray ns = new JsonArray();
        namespaces.forEach(ns::add);
        root.add("namespaces", ns);
        root.add("blocks", blocks);
        root.add("items", items);
        root.add("creative_tabs", tabs);
        root.add("biome_regions", biomeRegions());
        root.add("biome_layouts", biomeLayouts());
        root.add("vanilla_layout", vanillaLayout());
        // Every block's property names (vanilla's and the mods'), so the bridge can name the
        // states Horizon's world generation hands it.
        JsonObject properties = new JsonObject();
        for (Block block : BuiltInRegistries.BLOCK) {
            JsonArray names = new JsonArray();
            for (var property : block.getStateDefinition().getProperties()) {
                names.add(property.getName());
            }
            properties.add(BuiltInRegistries.BLOCK.getKey(block).toString(), names);
        }
        root.add("block_properties", properties);
        root.add("block_tints", blockTints());
        root.add("plant_grounds", plantGrounds());
        root.add("plants_asking", plantsAsking);
        root.add("keys", BridgeKeys.describe(warnings));
        // The loader's shared tags and the mods' own ingredient kinds, which Horizon has no loader for.
        try {
            root.add("common_tags", BridgeRecipeData.commonTags(dataLookups, warnings));
            root.add("custom_ingredients", BridgeRecipeData.customIngredients(registries(), warnings));
            JsonArray itemIds = new JsonArray();
            BuiltInRegistries.ITEM.keySet().forEach(id -> itemIds.add(id.toString()));
            root.add("item_ids", itemIds);
            root.add("loader_models", BridgeRecipeData.loaderModels(warnings));
        } catch (RuntimeException | LinkageError e) {
            warnings.add("the loader's tags and the mods' ingredients not read: " + e);
        }
        try {
            BridgeClient.inWorld(() -> root.add("baked_models", BridgeBakedModels.describe(new java.util.HashSet<>(namespaces), warnings)));
        } catch (RuntimeException | LinkageError e) {
            warnings.add("the mods' own model kinds not read: " + e);
        }
        try {
            root.add("creatures", BridgeCreatures.describe(warnings));
        root.add("creature_models", BridgeModels.describe(warnings));
        } catch (RuntimeException | LinkageError e) {
            warnings.add("the mods' creatures not read: " + e);
        }
        try {
            root.add("java_dimensions", BridgeDimensions.describe(warnings));
        } catch (RuntimeException | LinkageError e) {
            warnings.add("the mods' dimensions not read: " + e);
        }
        root.add("biome_changes", BridgeBiomes.describe(warnings));
        JsonArray mc = new JsonArray();
        modComponents.forEach(mc::add);
        root.add("mod_component_types_left_out", mc);
        // Horizon refuses all content for a component type that none of Minecraft's own items has.
        Set<String> vanilla = new java.util.TreeSet<>();
        for (Item item : BuiltInRegistries.ITEM) {
            if (BuiltInRegistries.ITEM.getKey(item).getNamespace().equals("minecraft")) {
                item.components().keySet().forEach(type -> vanilla.add(String.valueOf(BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(type))));
            }
        }
        JsonArray types = new JsonArray();
        vanilla.forEach(types::add);
        root.add("vanilla_component_types", types);
        JsonArray w = new JsonArray();
        warnings.forEach(w::add);
        root.add("warnings", w);
        return root;
    }

    // ---- blocks ----

    /** Minecraft's own block state properties. */
    private static final Set<Object> MINECRAFTS = new HashSet<>();

    static {
        for (var field : net.minecraft.world.level.block.state.properties.BlockStateProperties.class.getFields()) {
            try {
                MINECRAFTS.add(field.get(null));
            } catch (IllegalAccessException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    private JsonObject block(Identifier id, Block block, Set<Item> blockItems) {
        List<BlockState> states = block.getStateDefinition().getPossibleStates();
        for (BlockState state : states) {
            state.initCache();
        }
        BlockState def = block.defaultBlockState();
        List<Property<?>> props = sortedProperties(block);
        Block template = template(block, props);
        JsonObject decl = new JsonObject();
        decl.addProperty("id", id.toString());
        decl.addProperty("template", BuiltInRegistries.BLOCK.getKey(template).toString());
        decl.addProperty("java_class", block.getClass().getName());
        JsonObject fluid = props.size() == 1 && def.getLightEmission() == 0 && fluidDrawn(def) ? BridgeFluids.flows(def.getFluidState()) : null;
        if (fluid != null) {
            decl.add("fluid", fluid);
        }
        // Whether Horizon's template block behaves exactly as this block does (same class, same
        // settings): then its ticks and shape updates stay in Horizon; else they run in Copperbrew.
        decl.addProperty("java_own_behaviour", !sameBehaviour(block, template));
        // A portal (vanilla's Portal: an entity standing in it is sent somewhere by its own code).
        decl.addProperty("java_portal", block instanceof net.minecraft.world.level.block.Portal);
        // A block entity of the mods' own on a template with none: Horizon keeps one there so the
        // mod's renderer (what Copperbrew records of it) is drawn.
        decl.addProperty("java_block_entity", !(template instanceof net.minecraft.world.level.block.EntityBlock)
                && modBlockEntity(block));
        if (!props.isEmpty()) {
            JsonObject sp = new JsonObject();
            JsonObject ds = new JsonObject();
            for (Property<?> p : props) {
                ds.addProperty(p.getName(), valueName(def, p));
                if (template != Blocks.STONE && template != Blocks.DANDELION && MINECRAFTS.contains(p)) {
                    continue; // the template has it (but not one that a mod added to Minecraft's own block)
                }
                JsonObject one = new JsonObject();
                if (p instanceof BooleanProperty) {
                    one.addProperty("type", "boolean");
                } else {
                    one.addProperty("type", "enum");
                    JsonArray values = new JsonArray();
                    for (String v : valueNames(p)) {
                        values.add(v);
                    }
                    one.add("values", values);
                }
                sp.add(p.getName(), one);
            }
            if (sp.size() > 0) {
                decl.add("state_properties", sp);
            }
            decl.add("default_state", ds);
        }

        JsonObject p = new JsonObject();
        p.addProperty("hardness", block.defaultDestroyTime());
        p.addProperty("explosion_resistance", block.getExplosionResistance());
        p.addProperty("requires_tool", def.requiresCorrectToolForDrops());
        p.addProperty("friction", block.getFriction());
        p.addProperty("map_color", block.defaultMapColor().id);
        Block sound = soundBlocks.get(def.getSoundType());
        if (sound != null) {
            p.addProperty("sounds", BuiltInRegistries.BLOCK.getKey(sound).toString());
        } else {
            warnings.add("block " + id + ": its sounds match no vanilla block's; the template's are used");
        }
        if (!def.canOcclude() || block.getStateDefinition().getPossibleStates().stream().allMatch(s -> s.getOcclusionShape().isEmpty())) {
            p.addProperty("occludes", false);
        }
        if (def.getRenderShape() != RenderShape.MODEL && !fluidDrawn(def) || BridgeBlockRenders.byData(def)) {
            p.addProperty("render_shape", "INVISIBLE");
        }
        p.addProperty("push_reaction", def.getPistonPushReaction().name());
        p.addProperty("ignited_by_lava", def.ignitedByLava());
        p.addProperty("replaceable", def.canBeReplaced());
        p.addProperty("instrument", def.instrument().name());
        boolean anyTicks = false;
        boolean allTicks = true;
        for (BlockState s : states) {
            anyTicks |= s.isRandomlyTicking();
            allTicks &= s.isRandomlyTicking();
        }
        if (anyTicks && !allTicks) {
            warnings.add("block " + id + ": only some states tick randomly; declared as all");
        }
        p.addProperty("random_ticks", anyTicks);

        Map<String, Integer> light = new LinkedHashMap<>();
        for (BlockState s : states) {
            light.put(key(s, props), s.getLightEmission());
        }
        if (new LinkedHashSet<>(light.values()).size() == 1) {
            p.addProperty("light", def.getLightEmission());
        } else {
            decl.add("state_light", table(states, props, light, v -> new com.google.gson.JsonPrimitive(v)));
        }
        decl.add("properties", p);

        Map<String, JsonArray> outline = new LinkedHashMap<>();
        Map<String, JsonArray> collision = new LinkedHashMap<>();
        for (BlockState s : states) {
            outline.put(key(s, props), boxes(shape(getter -> s.getShape(getter, BlockPos.ZERO))));
            collision.put(key(s, props), boxes(shape(getter -> s.getCollisionShape(getter, BlockPos.ZERO))));
        }
        decl.add("shapes", table(states, props, outline, v -> v));
        if (!outline.equals(collision)) {
            decl.add("collision_shapes", table(states, props, collision, v -> v));
        }

        Item item = block.asItem();
        boolean ownItem = item instanceof BlockItem bi && bi.getBlock() == block
                && BuiltInRegistries.ITEM.getKey(item).equals(id);
        if (ownItem && !(template.asItem() instanceof BlockItem tbi && tbi.getBlock() == template)) {
            // Horizon makes a block's item from its template's, and this template (water, fire...)
            // has none: the block is declared without its item.
            warnings.add("block " + id + ": its item is left out; the template "
                    + BuiltInRegistries.BLOCK.getKey(template) + " has no item");
            ownItem = false;
        }
        decl.addProperty("item", ownItem);
        if (ownItem) {
            blockItems.add(item);
            JsonObject components = componentDiff(id, item.components(), template.asItem().components());
            BridgeItems.components(item, components);
            if (components.size() > 0) {
                decl.add("components", components);
            }
        }
        if (def.hasBlockEntity()) {
            decl.addProperty("java_block_entity", true);
        }
        return decl;
    }

    /** The block's properties sorted by name, as vanilla lays out a block's states. */
    private static List<Property<?>> sortedProperties(Block block) {
        List<Property<?>> props = new ArrayList<>(block.getStateDefinition().getProperties());
        props.sort((a, b) -> a.getName().compareTo(b.getName()));
        return props;
    }

    /**
     * The vanilla block with the nearest class in the mod block's hierarchy whose state
     * properties are the same names with the same values; {@code minecraft:stone} if none.
     */
    /**
     * Whether {@code block} behaves as {@code template}: the same class, and every field its
     * classes below {@link Block} declare holds an equal value (a sapling's tree, a leaf block's
     * particles). Block properties (hardness, sounds...) are Horizon's declaration, not behaviour.
     */
    /** A block entity of the block's, in no world; null if it has none. */
    static net.minecraft.world.level.block.entity.BlockEntity blockEntity(Block block) {
        if (!(block instanceof net.minecraft.world.level.block.EntityBlock entityBlock)) {
            return null;
        }
        return entityBlock.newBlockEntity(net.minecraft.core.BlockPos.ZERO, block.defaultBlockState());
    }

    /** Whether the block makes a block entity of a mod's own type (not vanilla's sign or head). */
    private static boolean modBlockEntity(Block block) {
        try {
            var made = blockEntity(block);
            if (made == null) {
                return false;
            }
            var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(made.getType());
            return type != null && !"minecraft".equals(type.getNamespace());
        } catch (RuntimeException | LinkageError e) {
            return true;
        }
    }

    private static boolean sameBehaviour(Block block, Block template) {
        if (block.getClass() != template.getClass()) {
            return false;
        }
        for (Class<?> c = block.getClass(); c != Block.class && c != null; c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    if (!java.util.Objects.equals(f.get(block), f.get(template))) {
                        return false;
                    }
                } catch (ReflectiveOperationException | RuntimeException e) {
                    return false;
                }
            }
        }
        return true;
    }

    private Block template(Block block, List<Property<?>> props) {
        Map<String, List<String>> want = signature(props);
        for (Class<?> c = block.getClass(); c != null && Block.class.isAssignableFrom(c); c = c.getSuperclass()) {
            if (c == Block.class) {
                break;
            }
            for (Block candidate : vanillaBlocks.getOrDefault(c, List.of())) {
                if (signature(sortedProperties(candidate)).equals(want)) {
                    return candidate;
                }
            }
        }
        // A plant of a class of its own: any plant that asks what it stands on will do.
        JsonArray on = props.stream().anyMatch(p -> p.getName().equals("half")) ? null
                : plantGrounds().getAsJsonArray(BuiltInRegistries.BLOCK.getKey(block).toString());
        return on != null && (on.size() > 0 || props.isEmpty()) ? Blocks.DANDELION : Blocks.STONE;
    }

    private static final String ASKS = "the plant asks which dimension it is in";
    private JsonObject plantGrounds;
    /** The plants whose own rule asks more than the ground: which dimension they stand in. */
    private final JsonArray plantsAsking = new JsonArray();

    /**
     * What each of the mods' plants may stand on, by its own rule, asked about every block: world
     * generation scatters plants on many threads, which can't each ask the mods' code.
     * shortcut: blocks of other engines are not known here (the bridge lets those tagged as dirt pass).
     */
    private JsonObject plantGrounds() {
        if (plantGrounds != null) {
            return plantGrounds;
        }
        JsonObject all = plantGrounds = new JsonObject();
        BlockPos at = new BlockPos(0, 64, 0);
        java.lang.reflect.Method may = null;
        for (var method : net.minecraft.world.level.block.VegetationBlock.class.getDeclaredMethods()) {
            if (method.getReturnType() == boolean.class && java.util.Arrays.equals(method.getParameterTypes(),
                    new Class<?>[] {BlockState.class, net.minecraft.world.level.BlockGetter.class, BlockPos.class})) {
                method.setAccessible(true);
                may = method;
            }
        }
        BlockState[] ground = new BlockState[1];
        var world = (net.minecraft.world.level.WorldGenLevel) java.lang.reflect.Proxy.newProxyInstance(
                HorizonExport.class.getClassLoader(), new Class<?>[] {net.minecraft.world.level.WorldGenLevel.class}, (self, method, given) -> {
                    if (method.getReturnType() == BlockState.class) {
                        return given[0].equals(at.below()) ? ground[0] : Blocks.AIR.defaultBlockState();
                    }
                    if (method.getReturnType() == net.minecraft.world.level.material.FluidState.class) {
                        return (given[0].equals(at.below()) ? ground[0] : Blocks.AIR.defaultBlockState()).getFluidState();
                    }
                    if (method.getReturnType() == net.minecraft.server.level.ServerLevel.class) {
                        throw new IllegalStateException(ASKS);
                    }
                    if (method.isDefault()) {
                        return java.lang.reflect.InvocationHandler.invokeDefault(self, method, given);
                    }
                    return method.getReturnType() == int.class ? (Object) 15 : null; // light, or a height nobody asks
                });
        for (Block plant : BuiltInRegistries.BLOCK) {
            Identifier id = BuiltInRegistries.BLOCK.getKey(plant);
            if (id.getNamespace().equals("minecraft") || !(plant instanceof net.minecraft.world.level.block.VegetationBlock)) {
                continue;
            }
            JsonArray on = new JsonArray();
            for (Block block : BuiltInRegistries.BLOCK) {
                ground[0] = block.defaultBlockState();
                boolean stands = false;
                try {
                    stands = plant.defaultBlockState().canSurvive(world, at);
                } catch (Throwable e) { // it wants more of the world than one block
                    try {
                        stands = may != null && (boolean) may.invoke(plant, ground[0], net.minecraft.world.level.EmptyBlockGetter.INSTANCE, at.below());
                    } catch (ReflectiveOperationException | RuntimeException f) {
                        // Not on this one.
                    }
                }
                if (stands) {
                    on.add(BuiltInRegistries.BLOCK.getKey(block).toString());
                }
            }
            all.add(id.toString(), on);
            for (BlockState state : plant.getStateDefinition().getPossibleStates()) {
                ground[0] = Blocks.GRASS_BLOCK.defaultBlockState();
                try {
                    state.canSurvive(world, at);
                } catch (Throwable e) {
                    if (ASKS.equals(e.getMessage())) {
                        plantsAsking.add(id.toString());
                        break;
                    }
                }
            }
        }
        return all;
    }

    private static Map<String, List<String>> signature(List<Property<?>> props) {
        Map<String, List<String>> sig = new TreeMap<>();
        for (Property<?> p : props) {
            sig.put(p.getName(), valueNames(p));
        }
        return sig;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<String> valueNames(Property<?> p) {
        List<String> names = new ArrayList<>();
        for (Object v : p.getPossibleValues()) {
            names.add(((Property) p).getName((Comparable) v));
        }
        return names;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String valueName(BlockState state, Property<?> p) {
        return ((Property) p).getName(state.getValue((Property) p));
    }

    private static String key(BlockState state, List<Property<?>> props) {
        StringBuilder sb = new StringBuilder();
        for (Property<?> p : props) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(valueName(state, p));
        }
        return sb.toString();
    }

    /** A shape in no more boxes than Horizon takes: the two that fill the least more together become one, until it fits. */
    private static List<AABB> atMost(int most, List<AABB> shape) {
        List<AABB> boxes = new ArrayList<>(shape);
        while (boxes.size() > most) {
            int first = 0;
            int second = 1;
            double least = Double.MAX_VALUE;
            for (int i = 0; i < boxes.size(); i++) {
                for (int j = i + 1; j < boxes.size(); j++) {
                    double more = volume(boxes.get(i).minmax(boxes.get(j))) - volume(boxes.get(i)) - volume(boxes.get(j));
                    if (more < least) {
                        least = more;
                        first = i;
                        second = j;
                    }
                }
            }
            boxes.set(first, boxes.get(first).minmax(boxes.remove(second)));
        }
        return boxes;
    }

    private static double volume(AABB box) {
        return box.getXsize() * box.getYsize() * box.getZsize();
    }

    /**
     * A block's shape with no world around it. One that asks a block entity and then has none (the
     * filler blocks of a large machine, whose shape is the machine's) is a full cube, not nothing:
     * Horizon keeps one shape per state, and an empty one is walked through and never clicked.
     */
    private static net.minecraft.world.phys.shapes.VoxelShape shape(
            java.util.function.Function<net.minecraft.world.level.BlockGetter, net.minecraft.world.phys.shapes.VoxelShape> of) {
        boolean[] asked = {false};
        var empty = (net.minecraft.world.level.BlockGetter) java.lang.reflect.Proxy.newProxyInstance(HorizonExport.class.getClassLoader(),
                new Class<?>[] {net.minecraft.world.level.BlockGetter.class}, (proxy, method, args) -> {
                    asked[0] |= method.getReturnType() == net.minecraft.world.level.block.entity.BlockEntity.class || method.getReturnType() == java.util.Optional.class;
                    try {
                        return method.invoke(EmptyBlockGetter.INSTANCE, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        var shape = of.apply(empty);
        return asked[0] && shape.isEmpty() ? net.minecraft.world.phys.shapes.Shapes.block() : shape;
    }

    private static JsonArray boxes(VoxelShape shape) {
        JsonArray list = new JsonArray();
        if (shape.isEmpty()) {
            return list;
        }
        for (AABB b : atMost(16, shape.toAabbs())) {
            JsonArray box = new JsonArray();
            box.add(round(b.minX));
            box.add(round(b.minY));
            box.add(round(b.minZ));
            box.add(round(b.maxX));
            box.add(round(b.maxY));
            box.add(round(b.maxZ));
            list.add(box);
        }
        return list;
    }

    private static double round(double v) {
        return Math.round(v * 1e6) / 1e6;
    }

    /**
     * A Horizon state table: the most common value as {@code default}, the others by their state's
     * values; a block without properties gets a default-only table.
     */
    private static <T> JsonObject table(List<BlockState> states, List<Property<?>> props, Map<String, T> byState,
            java.util.function.Function<T, JsonElement> json) {
        // A value decided by one property alone gets a table keyed by that property.
        for (Property<?> p : props) {
            Map<String, T> byValue = new LinkedHashMap<>();
            boolean decides = true;
            for (BlockState s : states) {
                T v = byState.get(key(s, props));
                T before = byValue.putIfAbsent(valueName(s, p), v);
                if (before != null && !before.equals(v)) {
                    decides = false;
                    break;
                }
            }
            if (decides && props.size() > 1) {
                return table(states, List.of(p), byValue, json, true);
            }
        }
        return table(states, props, byState, json, true);
    }

    private static <T> JsonObject table(List<BlockState> states, List<Property<?>> props, Map<String, T> byState,
            java.util.function.Function<T, JsonElement> json, boolean flat) {
        Map<T, Integer> counts = new LinkedHashMap<>();
        for (T v : byState.values()) {
            counts.merge(v, 1, Integer::sum);
        }
        T common = null;
        int best = -1;
        for (Map.Entry<T, Integer> e : counts.entrySet()) {
            if (e.getValue() > best) {
                best = e.getValue();
                common = e.getKey();
            }
        }
        JsonObject t = new JsonObject();
        if (!props.isEmpty() && counts.size() > 1) {
            JsonArray names = new JsonArray();
            props.forEach(p -> names.add(p.getName()));
            t.add("properties", names);
            JsonObject values = new JsonObject();
            for (Map.Entry<String, T> e : byState.entrySet()) {
                if (!Objects.equals(e.getValue(), common)) {
                    values.add(e.getKey(), json.apply(e.getValue()));
                }
            }
            t.add("values", values);
        }
        t.add("default", json.apply(common));
        return t;
    }

    // ---- items ----

    private JsonObject item(Identifier id, Item item) {
        Item template = itemTemplate(item);
        JsonObject decl = new JsonObject();
        decl.addProperty("id", id.toString());
        decl.addProperty("template", BuiltInRegistries.ITEM.getKey(template).toString());
        decl.addProperty("java_class", item.getClass().getName());
        if (item instanceof BlockItem bi) {
            decl.addProperty("block", BuiltInRegistries.BLOCK.getKey(bi.getBlock()).toString());
        }
        JsonObject worn = Worn.of(item);
        if (worn != null) {
            decl.add("java_worn", worn);
        }
        JsonObject components = componentDiff(id, item.components(), template.components());
        BridgeItems.components(item, components);
        JsonElement stack = components.remove("minecraft:max_stack_size");
        if (stack != null) {
            decl.add("max_stack_size", stack);
        }
        JsonElement rarity = components.remove("minecraft:rarity");
        if (rarity != null) {
            decl.add("rarity", rarity);
        }
        if (components.size() > 0) {
            decl.add("components", components);
        }
        return decl;
    }

    private Item itemTemplate(Item item) {
        for (Class<?> c = item.getClass(); c != null && Item.class.isAssignableFrom(c); c = c.getSuperclass()) {
            List<Item> candidates = vanillaItems.get(c);
            if (candidates != null && !candidates.isEmpty() && c != Item.class && c != BlockItem.class) {
                // Of the vanilla items of this class, the one whose name ends most like the mod
                // item's (a fir chest boat copies the oak chest boat, not the oak boat).
                String path = BuiltInRegistries.ITEM.getKey(item).getPath();
                Item best = candidates.get(0);
                int bestScore = -1;
                for (Item candidate : candidates) {
                    int score = BridgeEntities.commonSuffix(path, BuiltInRegistries.ITEM.getKey(candidate).getPath());
                    if (score > bestScore) {
                        best = candidate;
                        bestScore = score;
                    }
                }
                return best;
            }
        }
        return Items.STICK;
    }

    /** The components of {@code mod} that differ from {@code template}'s, as a component patch. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private JsonObject componentDiff(Identifier owner, DataComponentMap mod, DataComponentMap template) {
        JsonObject out = new JsonObject();
        Set<DataComponentType<?>> types = new LinkedHashSet<>(mod.keySet());
        types.addAll(template.keySet());
        for (DataComponentType<?> type : types) {
            if (type.isTransient()) {
                continue;
            }
            Object mv = mod.get(type);
            Object tv = template.get(type);
            if (Objects.equals(mv, tv)) {
                continue;
            }
            String name = String.valueOf(BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(type));
            if (!name.startsWith("minecraft:")) {
                // A component type a mod registered: Horizon takes it only from a code mod that
                // registers the type, which is the behaviour bridge's work.
                modComponents.add(name);
                continue;
            }
            if (mv == null) {
                out.add("!" + name, new JsonObject());
                continue;
            }
            try {
                JsonElement value = (JsonElement) ((DataComponentType) type).codecOrThrow().encodeStart(ops, mv).getOrThrow();
                if (mv instanceof Enum<?> && value.isJsonPrimitive() && value.getAsString().contains(":")) {
                    // A value a mod added to one of Minecraft's own lists (NeoForge's enum
                    // extensions: a rarity of its own): Horizon has vanilla's values only.
                    warnings.add(owner + ": component " + name + " is " + value.getAsString()
                            + ", a value its mod added to Minecraft's list; the template's is used");
                    continue;
                }
                out.add(name, value);
            } catch (RuntimeException e) {
                warnings.add(owner + ": component " + name + " not written: " + e.getMessage());
            }
        }
        return out;
    }

    // ---- creative tabs ----

    /** Each item as the first tab with it has it: some show nothing without the data they have there. */
    static final Map<net.minecraft.world.item.Item, ItemStack> SHOWN = new HashMap<>();

    private JsonObject tab(Identifier id, CreativeModeTab tab) {
        tab.buildContents(new CreativeModeTab.ItemDisplayParameters(
                net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS, false, bindComponents(warnings)));
        Collection<ItemStack> stacks = tab.getDisplayItems();
        JsonArray items = new JsonArray();
        Set<String> seen = new LinkedHashSet<>();
        for (ItemStack stack : stacks) {
            String item = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
            if (seen.add(item)) {
                SHOWN.put(stack.getItem(), stack);
                items.add(item);
            }
        }
        if (items.isEmpty()) {
            return null;
        }
        namespaces.add(id.getNamespace());
        JsonObject t = new JsonObject();
        t.addProperty("id", id.toString());
        String title = tab.getDisplayName().getString();
        t.addProperty("title", translations.getOrDefault(title, title));
        t.addProperty("icon", BuiltInRegistries.ITEM.getKey(tab.getIconItem().getItem()).toString());
        t.add("items", items);
        return t;
    }

    /** English names from the mods' own {@code lang/en_us.json}, for creative tab titles. */
    private void loadTranslations() {
        ClassLoader loader = HorizonExport.class.getClassLoader();
        for (String ns : namespaces) {
            try {
                Enumeration<java.net.URL> urls = loader.getResources("assets/" + ns + "/lang/en_us.json");
                while (urls.hasMoreElements()) {
                    try (InputStream in = urls.nextElement().openStream()) {
                        JsonObject lang = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8))
                                .getAsJsonObject();
                        for (Map.Entry<String, JsonElement> e : lang.entrySet()) {
                            if (e.getValue().isJsonPrimitive()) {
                                translations.putIfAbsent(e.getKey(), e.getValue().getAsString());
                            }
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                warnings.add("lang for " + ns + " not read: " + e);
            }
        }
    }
}
