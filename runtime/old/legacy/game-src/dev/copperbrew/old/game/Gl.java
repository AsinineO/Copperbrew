package dev.copperbrew.old.game;

import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;

/**
 * What the mods' code draws, read back from OpenGL: in its feedback mode the driver answers with each face
 * it would have drawn, moved to where it belongs. {@code dev.copperbrew.old.Opened} sends the calls below here
 * from every class of the game, so a change of texture is a mark between the faces.
 */
public final class Gl {
    private Gl() {
    }

    interface Sink {
        /** Something put between the faces with {@link #mark(Object)}. */
        void mark(Object mark);

        /** A face with {@code count} corners of {@link #SIZE} numbers in {@code v}: x, y, z in the window, red, green, blue, alpha, s, t, r, q. */
        void face(int count, float[] v, int texture, boolean culled);
    }

    static final int SIZE = 11;

    private record Texture(int id) {
    }

    private record Culled(boolean on) {
    }

    private static boolean recording;
    private static FloatBuffer buffer;
    private static final List<Object> MARKS = new ArrayList<>();
    /** The marks inside drawings kept as lists, which later recordings meet again: numbered below 0, and kept for good. */
    private static final List<Object> LISTED = new ArrayList<>();
    /** What the drawing code last said of the switches it does not get while recording. */
    private static final Map<Integer, Boolean> SWITCHES = new HashMap<>();
    private static boolean textured;
    private static int texture;
    private static int unit;

    static boolean recording() {
        return recording;
    }

    static void mark(Object mark) {
        if (GL11.glGetInteger(GL11.GL_LIST_INDEX) != 0) {
            LISTED.add(mark);
            GL11.glPassThrough(-LISTED.size());
            return;
        }
        GL11.glPassThrough(MARKS.size());
        MARKS.add(mark);
    }

    /** Switches held back while recording: they would change or leave out faces that Horizon lights and hides itself. */
    private static boolean held(int what) {
        return what == GL11.GL_LIGHTING || what == GL11.GL_CULL_FACE || what == GL11.GL_FOG;
    }

    private static void set(int what, boolean on) {
        if (recording && what == GL11.GL_TEXTURE_2D && unit == 0 && on != textured) {
            textured = on;
            mark(new Texture(on ? texture : 0));
        }
        if (recording && what == GL11.GL_SCISSOR_TEST && !on) {
            mark(Boolean.FALSE);
        }
        if (recording && held(what)) {
            SWITCHES.put(what, on);
            if (what == GL11.GL_CULL_FACE) {
                mark(new Culled(on));
            }
        } else if (on) {
            GL11.glEnable(what);
        } else {
            GL11.glDisable(what);
        }
    }

    public static void glEnable(int what) {
        set(what, true);
    }

    public static void glDisable(int what) {
        set(what, false);
    }

    public static void glBindTexture(int target, int id) {
        GL11.glBindTexture(target, id);
        if (recording && target == GL11.GL_TEXTURE_2D && unit == 0) {
            texture = id;
            if (textured) {
                mark(new Texture(id));
            }
        }
    }

    public static void glActiveTexture(int which) {
        GL13.glActiveTexture(which);
        unit = which - GL13.GL_TEXTURE0;
    }

    public static void glScissor(int x, int y, int w, int h) {
        GL11.glScissor(x, y, w, h);
        if (recording) {
            mark(new int[] {x, y, w, h});
        }
    }

    /** Runs {@code draw} and tells {@code sink} what it drew, in order. What it draws after failing is lost; the failure is thrown on. */
    static void record(Runnable draw, Sink sink) {
        if (recording) {
            throw new IllegalStateException("recording already");
        }
        if (buffer == null) {
            buffer = BufferUtils.createFloatBuffer(1 << 21);
        }
        MARKS.clear();
        SWITCHES.clear();
        glActiveTexture(GL13.GL_TEXTURE0);
        for (int what : new int[] {GL11.GL_LIGHTING, GL11.GL_CULL_FACE, GL11.GL_FOG}) {
            SWITCHES.put(what, GL11.glIsEnabled(what));
            GL11.glDisable(what);
        }
        textured = GL11.glIsEnabled(GL11.GL_TEXTURE_2D);
        texture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        boolean culled = SWITCHES.get(GL11.GL_CULL_FACE);
        int now = textured ? texture : 0;
        buffer.clear();
        GL11.glFeedbackBuffer(GL11.GL_3D_COLOR_TEXTURE, buffer);
        GL11.glRenderMode(GL11.GL_FEEDBACK);
        recording = true;
        RuntimeException failed = null;
        try {
            draw.run();
        } catch (RuntimeException | LinkageError e) {
            failed = e instanceof RuntimeException ? (RuntimeException) e : new IllegalStateException(e);
        }
        recording = false;
        int size = GL11.glRenderMode(GL11.GL_RENDER);
        SWITCHES.forEach((what, on) -> {
            if (on) {
                GL11.glEnable(what);
            } else {
                GL11.glDisable(what);
            }
        });
        if (size < 0) { // more than fits: this once is left out, the next has room
            buffer = BufferUtils.createFloatBuffer(buffer.capacity() * 2);
            size = 0;
        }
        float[] v = new float[SIZE * 16];
        for (int i = 0; i < size; ) {
            int token = (int) buffer.get(i++);
            switch (token) {
                case GL11.GL_PASS_THROUGH_TOKEN: {
                    int at = (int) buffer.get(i++);
                    Object mark = at < 0 ? LISTED.get(-at - 1) : MARKS.get(at);
                    if (mark instanceof Texture) {
                        now = ((Texture) mark).id;
                    } else if (mark instanceof Culled) {
                        culled = ((Culled) mark).on;
                    } else {
                        sink.mark(mark);
                    }
                    break;
                }
                case GL11.GL_POLYGON_TOKEN: {
                    int count = (int) buffer.get(i++);
                    if (count <= 16) {
                        for (int k = 0; k < count * SIZE; k++) {
                            v[k] = buffer.get(i + k);
                        }
                        sink.face(count, v, now, culled);
                    }
                    i += count * SIZE;
                    break;
                }
                case GL11.GL_LINE_TOKEN:
                case GL11.GL_LINE_RESET_TOKEN:
                    i += 2 * SIZE;
                    break;
                default: // a point, or a corner of a picture
                    i += SIZE;
            }
        }
        if (failed != null) {
            throw failed;
        }
    }
}
