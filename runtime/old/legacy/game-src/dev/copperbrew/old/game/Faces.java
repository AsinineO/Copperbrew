package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Arrays;

/** Faces as the ops Horizon replays in its world ({@code dev.copperbrew.fabric.game.Faces}); triangles that make up a rectangle become one. */
final class Faces {
    private final JsonArray ops;
    private float[] triangle;
    private String of;

    Faces(JsonArray ops) {
        this.ops = ops;
    }

    /** A face: each corner x, y, z, u, v; {@code texture} null for one of no picture. */
    void add(String texture, int count, float[] corners, int argb, boolean twoSided) {
        if (texture == null || argb >>> 24 == 0) {
            return; // shortcut: faces of a plain colour are left out, until Horizon has a white picture to tint
        }
        String key = texture + argb + twoSided;
        if (count == 3) {
            float[] now = Arrays.copyOf(corners, 15);
            float[] joined = key.equals(of) ? join(triangle, now) : null;
            if (joined != null) {
                triangle = null;
                of = null;
                put(texture, joined, argb, twoSided);
                return;
            }
            flush();
            triangle = now;
            of = key;
            pending = () -> put(texture, new float[] {now[0], now[1], now[2], now[3], now[4], now[5], now[6], now[7], now[8], now[9],
                    now[10], now[11], now[12], now[13], now[14], now[10], now[11], now[12], now[13], now[14]}, argb, twoSided);
            return;
        }
        flush();
        for (int i = 1; i + 1 < count; i += 2) { // more than four: a fan of them
            float[] quad = new float[20];
            int[] which = {0, i, i + 1, Math.min(i + 2, count - 1)};
            for (int k = 0; k < 4; k++) {
                System.arraycopy(corners, which[k] * 5, quad, k * 5, 5);
            }
            put(texture, quad, argb, twoSided);
        }
    }

    private Runnable pending;

    /** A triangle nothing joined goes as it is. */
    void flush() {
        if (triangle != null) {
            pending.run();
            triangle = null;
            of = null;
        }
    }

    private static boolean same(float[] a, int i, float[] b, int j) {
        for (int k = 0; k < 5; k++) {
            if (Math.abs(a[i * 5 + k] - b[j * 5 + k]) > 1e-3f) {
                return false;
            }
        }
        return true;
    }

    /** Two triangles with an edge in common and their other corners across it from each other, as one face; or null. */
    static float[] join(float[] a, float[] b) {
        if (a == null) {
            return null;
        }
        for (int i = 0; i < 3; i++) {
            int next = (i + 1) % 3;
            for (int j = 0; j < 3; j++) {
                if (same(a, i, b, (j + 1) % 3) && same(a, next, b, j)) {
                    int far = (j + 2) % 3;
                    int last = (i + 2) % 3;
                    for (int k = 0; k < 3; k++) { // a rectangle's corners: opposite ones have one middle
                        if (Math.abs(a[i * 5 + k] + a[next * 5 + k] - a[last * 5 + k] - b[far * 5 + k]) > 2e-2f) {
                            return null;
                        }
                    }
                    float[] out = new float[20];
                    System.arraycopy(a, i * 5, out, 0, 5);
                    System.arraycopy(b, far * 5, out, 5, 5);
                    System.arraycopy(a, next * 5, out, 10, 5);
                    System.arraycopy(a, last * 5, out, 15, 5);
                    return out;
                }
            }
        }
        return null;
    }

    private void put(String texture, float[] corners, int argb, boolean twoSided) {
        int tint = argb & 0xFFFFFF;
        JsonArray v = null;
        if (ops.size() > 0) {
            JsonObject last = ops.get(ops.size() - 1).getAsJsonObject();
            if ("quads".equals(last.get("t").getAsString()) && last.get("tint").getAsInt() == tint && last.get("sprite").getAsString().equals(texture)) {
                v = last.getAsJsonArray("v");
            }
        }
        if (v == null) {
            JsonObject op = new JsonObject();
            op.addProperty("t", "quads");
            op.addProperty("sprite", texture);
            op.addProperty("tint", tint);
            v = new JsonArray();
            op.add("v", v);
            ops.add(op);
        }
        side(v, corners, 1);
        if (twoSided) {
            side(v, corners, 3);
        }
    }

    /** Horizon's corners take the picture's (u0, v0), (u0, v1), (u1, v1), (u1, v0): the first is one whose next has the same u. */
    private static void side(JsonArray out, float[] c, int step) {
        int start = 0;
        float best = Float.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            float off = Math.abs(c[i * 5 + 3] - c[(i + step) % 4 * 5 + 3]);
            if (off < best - 1e-6f) {
                best = off;
                start = i;
            }
        }
        for (int k = 0; k < 4; k++) {
            for (int i = 0; i < 3; i++) {
                out.add(Math.round(c[(start + k * step) % 4 * 5 + i] * 10000f) / 10000f);
            }
        }
        int opposite = (start + 2) % 4;
        for (float t : new float[] {c[start * 5 + 3], c[start * 5 + 4], c[opposite * 5 + 3], c[opposite * 5 + 4]}) {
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
