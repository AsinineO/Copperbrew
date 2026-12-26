package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** The light at a place, as Horizon has it. */
final class Lights {
    private Lights() {
    }

    static final LightBoxes BOXES = new LightBoxes();

    /** The block and sky light there, or full daylight where Horizon cannot say. */
    static int[] at(BridgeWorld world, int x, int y, int z) {
        if (Bridge.alone()) {
            return new int[] {0, 15};
        }
        String box = BOXES.box(world.name, x >> 3, y >> 3, z >> 3, () -> {
            JsonObject q = Bridge.question(world, "light");
            JsonArray corner = new JsonArray();
            java.util.Arrays.asList(x & ~7, y & ~7, z & ~7).forEach(i -> corner.add(new com.google.gson.JsonPrimitive(i)));
            q.add("box", corner);
            JsonObject a = Bridge.ask(q);
            return a.has("light") ? a.get("light").getAsString() : "";
        });
        int light = box.isEmpty() ? 15 : box.charAt((y & 7) << 6 | (z & 7) << 3 | x & 7) - 0x100;
        return new int[] {light >> 4, light & 15};
    }
}
