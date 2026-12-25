package dev.copperbrew.old.game;

import com.google.gson.JsonArray;

/** A block's place, which this game passes as three numbers. */
record At(int x, int y, int z) {
    static At of(JsonArray a) {
        return new At(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt());
    }

    JsonArray json() {
        return Bridge.array(x, y, z);
    }
}
