package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * Faces the mods' renderers drew, as ops for Horizon: {@code {"t": "quads", "sprite", "tint", "v"}},
 * where {@code v} holds 16 numbers a face (its four corners in blocks, then two opposite corners of
 * its texture rectangle in texels, 16 a side), the first corner being the one with the first pair.
 */
final class Faces {
    private Faces() {
    }

    /**
     * Adds a face: {@code at} its corners (x, y, z each), {@code uv} their places on the texture
     * (0 to 1 over it), {@code argb} its colour. One of the last op's texture and colour joins it.
     */
    static void add(JsonArray ops, String sprite, float[] at, float[] uv, int argb, boolean twoSided) {
        int tint = argb & 0xFFFFFF;
        JsonArray v = null;
        if (!ops.isEmpty()) {
            JsonObject last = ops.get(ops.size() - 1).getAsJsonObject();
            if ("quads".equals(last.get("t").getAsString()) && last.get("tint").getAsInt() == tint
                    && last.get("sprite").getAsString().equals(sprite)) {
                v = last.getAsJsonArray("v");
            }
        }
        if (v == null) {
            JsonObject op = new JsonObject();
            op.addProperty("t", "quads");
            op.addProperty("sprite", sprite);
            op.addProperty("tint", tint);
            v = new JsonArray();
            op.add("v", v);
            ops.add(op);
        }
        side(v, at, uv, 1);
        if (twoSided) {
            side(v, at, uv, 3); // Horizon hides backs: the back is a face of its own
        }
    }

    /**
     * Horizon gives a face's corners the texture rectangle's (u0, v0), (u0, v1), (u1, v1), (u1, v0):
     * the first corner is one whose next has the same u, so turned and mirrored textures stay so.
     */
    private static void side(JsonArray out, float[] at, float[] uv, int step) {
        int start = 0;
        float best = Float.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            int next = (i + step) % 4;
            float off = Math.abs(uv[i * 2] - uv[next * 2]);
            if (off < best - 1e-6f) {
                best = off;
                start = i;
            }
        }
        for (int k = 0; k < 4; k++) {
            int corner = (start + k * step) % 4;
            for (int i = 0; i < 3; i++) {
                out.add(Math.round(at[corner * 3 + i] * 10000f) / 10000f);
            }
        }
        int opposite = (start + 2) % 4;
        for (float t : new float[] {uv[start * 2], uv[start * 2 + 1], uv[opposite * 2], uv[opposite * 2 + 1]}) {
            out.add(Math.round(t * 160000f) / 10000f);
        }
    }

    /** The faces' numbers as text of their bytes, for sending: written out as numbers they took most of a creature's tick. */
    static JsonArray pack(JsonArray ops) {
        for (com.google.gson.JsonElement op : ops) {
            JsonObject faces = op.getAsJsonObject();
            if (faces.has("v") && faces.get("v").isJsonArray()) {
                JsonArray v = faces.getAsJsonArray("v");
                java.nio.ByteBuffer bytes = java.nio.ByteBuffer.allocate(v.size() * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                for (com.google.gson.JsonElement one : v) {
                    bytes.putFloat(one.getAsFloat());
                }
                faces.addProperty("v", java.util.Base64.getEncoder().encodeToString(bytes.array()));
            }
        }
        return ops;
    }
}
