package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Values by state, as the exports write them. */
final class Tables {
    private Tables() {
    }

    /** The commonest value as {@code default}, the others by their states' values of these properties. */
    static JsonObject table(List<String> properties, Map<String, JsonElement> values) {
        Map<JsonElement, Integer> counts = new LinkedHashMap<>();
        values.values().forEach(v -> counts.merge(v, 1, Integer::sum));
        JsonElement common = java.util.Collections.max(counts.entrySet(), Map.Entry.comparingByValue()).getKey();
        JsonObject out = new JsonObject();
        if (counts.size() > 1) {
            JsonArray named = new JsonArray();
            properties.forEach(p -> named.add(new JsonPrimitive(p)));
            out.add("properties", named);
            JsonObject others = new JsonObject();
            values.forEach((key, value) -> {
                if (!value.equals(common)) {
                    others.add(key, value);
                }
            });
            out.add("values", others);
        }
        out.add("default", common);
        return out;
    }
}
