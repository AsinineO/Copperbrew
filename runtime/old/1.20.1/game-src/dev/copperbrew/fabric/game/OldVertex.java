package dev.copperbrew.fabric.game;

import com.mojang.blaze3d.vertex.VertexConsumer;

/** A vertex as Minecraft 1.20.1 and before draw one, handed on in the steps later versions take. */
abstract class OldVertex implements VertexConsumer {
    public abstract VertexConsumer addVertex(float x, float y, float z);

    public abstract VertexConsumer setColor(int red, int green, int blue, int alpha);

    public abstract VertexConsumer setUv(float u, float v);

    public abstract VertexConsumer setUv1(int u, int v);

    public abstract VertexConsumer setUv2(int u, int v);

    public abstract VertexConsumer setNormal(float x, float y, float z);

    @Override
    public VertexConsumer vertex(double x, double y, double z) {
        return addVertex((float) x, (float) y, (float) z);
    }

    @Override
    public VertexConsumer color(int red, int green, int blue, int alpha) {
        return setColor(red, green, blue, alpha);
    }

    @Override
    public VertexConsumer uv(float u, float v) {
        return setUv(u, v);
    }

    @Override
    public VertexConsumer overlayCoords(int u, int v) {
        return setUv1(u, v);
    }

    @Override
    public VertexConsumer uv2(int u, int v) {
        return setUv2(u, v);
    }

    @Override
    public VertexConsumer normal(float x, float y, float z) {
        return setNormal(x, y, z);
    }

    @Override
    public void endVertex() {
    }

    @Override
    public void defaultColor(int red, int green, int blue, int alpha) {
    }

    @Override
    public void unsetDefaultColor() {
    }
}
