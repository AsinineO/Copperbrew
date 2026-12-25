package dev.copperbrew.since;

import java.nio.FloatBuffer;

/** Minecraft 1.16.5's matrices as those later versions use (JOML's), which the bridge reads. */
public final class Joml {
    private Joml() {
    }

    public static org.joml.Matrix4f of(com.mojang.math.Matrix4f matrix) {
        FloatBuffer columns = FloatBuffer.allocate(16);
        matrix.store(columns);
        return new org.joml.Matrix4f().set(columns.array());
    }

    public static com.mojang.math.Quaternion of(org.joml.Quaternionf turn) {
        return new com.mojang.math.Quaternion(turn.x, turn.y, turn.z, turn.w);
    }
}
