package dev.copperbrew.fabric.game;

import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.function.Consumer;
import java.util.List;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;

/** The buffers a screen draws models into (the player, a mob, a turning block): their faces go to the screen's ops when it is done with them. */
final class GuiModels extends MultiBufferSource.BufferSource {
    private final Consumer<List<OldDraw.Quad>> screen;
    private OldDraw drawn = new OldDraw();

    GuiModels(Consumer<List<OldDraw.Quad>> screen) {
        super(null, new java.util.LinkedHashMap<>());
        this.screen = screen;
    }

    @Override
    public VertexConsumer getBuffer(RenderType type) {
        return drawn.getBuffer(type);
    }

    @Override
    public void endBatch() {
        List<OldDraw.Quad> quads = drawn.quads();
        drawn = new OldDraw();
        if (!quads.isEmpty()) {
            screen.accept(quads);
        }
    }

    /** The rest of the model is yet to come: its faces are put in order together. */
    @Override
    public void endBatch(RenderType type) {
    }

    // Not in 1.16.5, hence no @Override.
    public void endLastBatch() {
    }
}
