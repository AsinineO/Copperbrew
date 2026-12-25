package dev.copperbrew.fabric.game;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import net.neoforged.neoforge.common.conditions.ICondition;

/**
 * The mods' data files that load only when a condition holds, answered by the loader's own code with
 * the mods loaded, where Horizon cannot answer (a condition a mod registered, another mod loaded).
 */
final class OldConditions {
    private OldConditions() {
    }

    /** Horizon answers these itself. */
    private static final Set<String> HORIZON = Set.of("true", "false", "not", "and", "or", "item_exists", "tag_empty");

    /** File path to whether it loads. */
    static JsonObject answers() {
        JsonObject answers = new JsonObject();
        BridgeResources data = new BridgeResources("data");
        for (String folder : new String[] {"recipe", "recipes", "advancement", "advancements", "loot_table", "loot_tables"}) {
            for (var id : data.listResources(folder, name -> name.getPath().endsWith(".json")).keySet()) {
                JsonElement conditions = null;
                try (var reader = new InputStreamReader(data.getResource(id).get().open(), StandardCharsets.UTF_8)) {
                    JsonElement json = JsonParser.parseReader(reader);
                    if (!json.isJsonObject()) {
                        continue;
                    }
                    conditions = conditions(json.getAsJsonObject());
                } catch (java.io.IOException | RuntimeException e) {
                    continue; // unreadable to Horizon too
                }
                if (conditions == null || !conditions.isJsonArray() || !needsJava(conditions)) {
                    continue;
                }
                boolean holds;
                try {
                    holds = holds(conditions.getAsJsonArray());
                } catch (RuntimeException e) {
                    holds = false; // it asks for what only a running world has
                }
                answers.addProperty("data/" + id.getNamespace() + "/" + id.getPath(), holds);
            }
        }
        return answers;
    }

    private static JsonElement conditions(JsonObject json) {
        for (String key : new String[] {"neoforge:conditions", "forge:conditions", "conditions"}) {
            if (json.has(key)) {
                return json.get(key);
            }
        }
        // Forge's recipe that is one of several: the packs take the first.
        return json.has("recipes") && json.get("recipes").isJsonArray() && json.getAsJsonArray("recipes").size() > 0
                && json.getAsJsonArray("recipes").get(0).isJsonObject()
                ? json.getAsJsonArray("recipes").get(0).getAsJsonObject().get("conditions") : null;
    }

    private static boolean holds(com.google.gson.JsonArray conditions) {
        for (ICondition condition : ICondition.LIST_CODEC.parse(JsonOps.INSTANCE, conditions).getOrThrow()) {
            if (!condition.test(ICondition.IContext.EMPTY)) {
                return false;
            }
        }
        return true;
    }

    private static boolean needsJava(JsonElement element) {
        if (element.isJsonArray()) {
            for (JsonElement e : element.getAsJsonArray()) {
                if (needsJava(e)) {
                    return true;
                }
            }
        } else if (element.isJsonObject()) {
            JsonObject object = element.getAsJsonObject();
            if (object.has("type") && object.get("type").isJsonPrimitive()) {
                String type = object.get("type").getAsString();
                int colon = type.indexOf(':');
                if (colon < 0 || !type.substring(0, colon).endsWith("forge") || !HORIZON.contains(type.substring(colon + 1))) {
                    return true;
                }
            }
            for (var entry : object.entrySet()) {
                if (needsJava(entry.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }
}
