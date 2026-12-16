package cb.modlib;

import java.util.*;
import kotlinx.serialization.json.*;

/**
 * Kotlin's standard library and kotlinx.serialization, as bundled in Kotlin for Forge (on the
 * classpath at run time; never copied into this repository), called from Java.
 */
public final class KotlinJson {
    public static String run() {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < 3000; i++) {
            if (i > 0) json.append(',');
            json.append("{\"id\":").append(i).append(",\"name\":\"item_").append(i % 97)
                .append("\",\"tags\":[\"a\",\"b\",\"").append(i % 5).append("\"],\"weight\":").append(i * 0.25).append('}');
        }
        json.append(']');
        JsonElement root = Json.Default.parseToJsonElement(json.toString());
        JsonArray array = JsonElementKt.getJsonArray(root);
        long ids = 0;
        double weight = 0;
        int tags = 0;
        Set<String> names = new TreeSet<>();
        for (JsonElement e : array) {
            JsonObject o = JsonElementKt.getJsonObject(e);
            ids += JsonElementKt.getInt(JsonElementKt.getJsonPrimitive(o.get("id")));
            weight += JsonElementKt.getDouble(JsonElementKt.getJsonPrimitive(o.get("weight")));
            tags += JsonElementKt.getJsonArray(o.get("tags")).size();
            names.add(JsonElementKt.getJsonPrimitive(o.get("name")).getContent());
        }
        List<Integer> sorted = kotlin.collections.CollectionsKt.sortedDescending(Arrays.asList(5, 3, 9, 1, 7));
        String back = Json.Default.encodeToString(JsonElement.Companion.serializer(), array.get(42));
        return "items=" + array.size() + "\nids=" + ids + "\nweight=" + weight + "\ntags=" + tags + "\nnames=" + names.size()
            + "\nsorted=" + sorted + "\nback=" + back + "\nreversed=" + kotlin.text.StringsKt.reversed("copperbrew") + "\n";
    }
}
