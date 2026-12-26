package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The light Horizon told of, by boxes of 8 blocks. Only a box never seen is asked for at once; one
 * known for a second is used as it is while its light now is asked for with the tick's answer
 * ({@code light_wanted}) and comes with the next tick ({@code lights}).
 */
final class LightBoxes {
    private static final class Box {
        String light;
        long at;
        boolean wanted;
    }

    private static final long SECOND = 1_000_000_000L;
    private final Map<Object, Box> known = new HashMap<>();
    private JsonArray wanted = new JsonArray();
    private long swept;

    String box(String dimension, int x, int y, int z, Supplier<String> ask) {
        Object at = Arrays.<Object>asList(dimension, x, y, z);
        Box box = known.get(at);
        long now = System.nanoTime();
        if (box == null || now - box.at > 5 * SECOND) {
            String light = ask.get();
            box = new Box();
            box.light = light;
            box.at = now;
            known.put(at, box);
        } else if (!box.wanted && now - box.at > SECOND) {
            box.wanted = true;
            JsonArray one = new JsonArray();
            one.add(new JsonPrimitive(dimension));
            for (int i : new int[] {x, y, z}) {
                one.add(new JsonPrimitive(i));
            }
            wanted.add(one);
        }
        return box.light;
    }

    void wanted(JsonObject done) {
        if (wanted.size() > 0) {
            done.add("light_wanted", wanted);
            wanted = new JsonArray();
        }
    }

    void learn(JsonObject request) {
        long now = System.nanoTime();
        if (request.has("lights")) {
            for (JsonElement e : request.getAsJsonArray("lights")) {
                JsonArray one = e.getAsJsonArray();
                Box box = known.get(Arrays.<Object>asList(one.get(0).getAsString(), one.get(1).getAsInt(), one.get(2).getAsInt(), one.get(3).getAsInt()));
                if (box != null) {
                    box.light = one.get(4).getAsString();
                    box.at = now;
                    box.wanted = false;
                }
            }
        }
        if (now - swept > 5 * SECOND) {
            swept = now;
            for (Iterator<Box> each = known.values().iterator(); each.hasNext();) {
                if (now - each.next().at > 5 * SECOND) {
                    each.remove();
                }
            }
        }
    }
}
