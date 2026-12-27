package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

/**
 * Whole faces that look different beside their own kind (casings, framed glass): a mod's model code decides, asked
 * here for each of the 47 ways a face's neighbours can join. Each answer is drawn as a picture, and the pack writes
 * them as connected textures, a form Horizon draws by itself.
 *
 * <p>shortcut: only what joins its own block does so (not a casing and a shaft in one), and a moving picture keeps
 * its first frame; ask with other neighbours too when a mod's look needs it.
 */
final class BridgeJoined {
    /** The state's faces with this around it, of one side at least (null: of all). Each {@code [texture, side, tint, shaded, 12 corners, 8 texture coordinates]}. */
    interface Baker {
        void bake(BlockState state, net.minecraft.client.renderer.block.BlockAndTintGetter around, net.minecraft.core.Direction side,
            JsonObject textures, JsonArray quads) throws ReflectiveOperationException;
    }

    private static final int U = 1;
    private static final int UR = 2;
    private static final int R = 4;
    private static final int DR = 8;
    private static final int D = 16;
    private static final int DL = 32;
    private static final int L = 64;
    private static final int UL = 128;
    /** The neighbours each tile joins, in the order of OptiFine's {@code ctm} method. */
    private static final int[] TILES = {0, R, R | L, L, R | D, D | L, U | R | D, R | D | L, U | UR | R | D | L, U | R | DR | D | L,
        U | R | D | DL | L | UL, U | UR | R | D | L | UL, D, R | DR | D, R | DR | D | DL | L, D | DL | L, U | R, U | L, U | R | L, U | D | L,
        U | R | D | L | UL, U | R | D | DL | L, U | R | DR | D | DL | L, U | UR | R | DR | D | L, U | D, U | UR | R | DR | D, 255,
        U | D | DL | L | UL, U | R | DR | D, R | D | DL | L, U | UR | R | D, R | DR | D | L, U | UR | R | D | DL | L | UL,
        U | UR | R | DR | D | L | UL, U | UR | R | D | DL | L, U | R | DR | D | L | UL, U, U | UR | R, U | UR | R | L | UL, U | L | UL,
        U | UR | R | L, U | D | L | UL, U | R | L | UL, U | D | DL | L, U | R | DR | D | DL | L | UL, U | UR | R | DR | D | DL | L, U | R | D | L};
    /** Each side: its name, out of the block, and where its picture's right and up point. */
    private static final Object[][] SIDES = {
        {"down", new int[] {0, -1, 0}, new int[] {1, 0, 0}, new int[] {0, 0, 1}},
        {"up", new int[] {0, 1, 0}, new int[] {1, 0, 0}, new int[] {0, 0, -1}},
        {"north", new int[] {0, 0, -1}, new int[] {-1, 0, 0}, new int[] {0, 1, 0}},
        {"south", new int[] {0, 0, 1}, new int[] {1, 0, 0}, new int[] {0, 1, 0}},
        {"west", new int[] {-1, 0, 0}, new int[] {0, 0, 1}, new int[] {0, 1, 0}},
        {"east", new int[] {1, 0, 0}, new int[] {0, 0, -1}, new int[] {0, 1, 0}}};

    private final BridgeResources assets;
    private final Map<String, BufferedImage> pictures = new HashMap<>();
    private final Map<String, String> made = new java.util.concurrent.ConcurrentHashMap<>();
    /** {@code {name: {"connect": "block" or "state", "tiles": [5 pictures and more], "whole": {way to join: number in tiles}}}}. */
    final JsonObject looks = new JsonObject();

    BridgeJoined(BridgeResources assets) {
        this.assets = assets;
        ImageIO.setUseCache(false); // else each of the many thousand pictures goes through a file of its own
    }

    /** Puts a joining picture in place of each side of {@code quads} that joins. */
    void join(BlockState state, JsonObject textures, JsonArray quads, Baker baker) throws ReflectiveOperationException, IOException {
        for (Object[] side : SIDES) {
            List<JsonArray> alone = faces(quads, side);
            Side all = joins(state, textures, alone, side, baker);
            if (all == null) {
                continue;
            }
            // Side by side, as Minecraft asks models from all its chunk builders at once.
            List<Side> each = java.util.Arrays.stream(TILES).parallel().mapToObj(mask -> {
                try {
                    return ask(state, state, side, mask, baker);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }).toList();
            if (each.stream().anyMatch(java.util.Objects::isNull)) {
                continue;
            }
            List<String> painted = each.parallelStream().map(one -> picture(one, side)).toList();
            if (painted.contains("")) {
                continue;
            }
            JsonObject look = compact(painted);
            look.addProperty("connect", "state");
            for (BlockState other : some(state.getBlock().getStateDefinition().getPossibleStates())) {
                Side beside = other == state ? null : ask(state, other, side, 255, baker);
                if (beside != null && beside.drawn().equals(all.drawn())) {
                    look.addProperty("connect", "block");
                    break;
                }
            }
            String name = UUID.nameUUIDFromBytes(look.toString().getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
            looks.add(name, look);
            JsonArray first = alone.get(0);
            for (JsonArray quad : alone) {
                quads.remove(quad);
            }
            textures.addProperty("j" + name, "copperbrew_bridge:block/joined/" + name);
            quads.add(whole("j" + name, side, first));
        }
    }

    /** The ways to join whose quarters make up every other: none, all, up and down, left and right, all but the corners. */
    private static final int[] QUARTERS = {0, 255, U | D, L | R, U | R | D | L};

    /** The 47 pictures as OptiFine's {@code ctm_compact}: five to cut quarters from, and whole those that are not made of them. */
    private static JsonObject compact(List<String> painted) throws IOException {
        List<String> tiles = new ArrayList<>();
        List<BufferedImage> five = new ArrayList<>();
        for (int mask : QUARTERS) {
            String tile = painted.get(java.util.Arrays.stream(TILES).boxed().toList().indexOf(mask));
            tiles.add(tile);
            five.add(ImageIO.read(new java.io.ByteArrayInputStream(Base64.getDecoder().decode(tile))));
        }
        JsonObject whole = new JsonObject();
        for (int i = 0; i < TILES.length; i++) {
            if (!made(ImageIO.read(new java.io.ByteArrayInputStream(Base64.getDecoder().decode(painted.get(i)))), five, TILES[i])) {
                int at = tiles.lastIndexOf(painted.get(i));
                if (at < 5) {
                    at = tiles.size();
                    tiles.add(painted.get(i));
                }
                whole.addProperty(Integer.toString(i), at);
            }
        }
        JsonObject look = new JsonObject();
        JsonArray all = new JsonArray();
        tiles.forEach(all::add);
        look.add("tiles", all);
        look.add("whole", whole);
        return look;
    }

    private static boolean made(BufferedImage picture, List<BufferedImage> five, int mask) {
        int size = picture.getWidth();
        for (BufferedImage one : five) {
            if (one.getWidth() != size) {
                return false;
            }
        }
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                boolean up = y < size / 2;
                boolean left = x < size / 2;
                boolean vertical = (mask & (up ? U : D)) != 0;
                boolean horizontal = (mask & (left ? L : R)) != 0;
                boolean corner = (mask & (up ? left ? UL : UR : left ? DL : DR)) != 0;
                int from = vertical && horizontal ? corner ? 1 : 4 : vertical ? 2 : horizontal ? 3 : 0;
                if (picture.getRGB(x, y) != five.get(from).getRGB(x, y)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** A few states from all over the list: a block can have thousands. */
    static List<BlockState> some(List<BlockState> states) {
        List<BlockState> out = new ArrayList<>();
        for (int i = 0; i < Math.min(4, states.size()); i++) {
            out.add(states.get(i * (states.size() - 1) / Math.max(1, Math.min(4, states.size()) - 1)));
        }
        return out;
    }

    /** Whether any side of a few of the block's states looks different among its own. */
    static boolean joins(List<BlockState> states, Baker baker) throws ReflectiveOperationException {
        for (BlockState state : some(states)) {
            JsonObject textures = new JsonObject();
            JsonArray quads = new JsonArray();
            baker.bake(state, around(Map.of(BlockPos.ZERO, state)), null, textures, quads);
            for (Object[] side : SIDES) {
                if (joins(state, textures, faces(quads, side), side, baker) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The side with its own kind all around it, if that is not how it looks alone; else null. */
    private static Side joins(BlockState state, JsonObject textures, List<JsonArray> alone, Object[] side, Baker baker) throws ReflectiveOperationException {
        Side all = alone.isEmpty() ? null : ask(state, state, side, 255, baker);
        return all == null || all.drawn().equals(new Side(textures, alone).drawn()) ? null : all;
    }

    /** One side's faces, and the textures they name. */
    private static final class Side {
        final JsonObject textures;
        final List<JsonArray> quads;

        Side(JsonObject textures, List<JsonArray> quads) {
            this.textures = textures;
            this.quads = quads;
        }

        /** The faces as text that is the same for the same look: textures are numbered as each bake met them. */
        String drawn() {
            StringBuilder out = new StringBuilder();
            for (JsonArray quad : quads) {
                out.append(textures.get(quad.get(0).getAsString())).append(quad.get(2));
                for (int i = 4; i < 24; i++) {
                    out.append(' ').append(quad.get(i));
                }
            }
            return out.toString();
        }
    }

    private static Side ask(BlockState state, BlockState beside, Object[] side, int mask, Baker baker) throws ReflectiveOperationException {
        JsonObject textures = new JsonObject();
        JsonArray quads = new JsonArray();
        int[] r = (int[]) side[2];
        int[] u = (int[]) side[3];
        Map<BlockPos, BlockState> there = new HashMap<>();
        there.put(BlockPos.ZERO, state);
        int[][] steps = {{0, 1}, {1, 1}, {1, 0}, {1, -1}, {0, -1}, {-1, -1}, {-1, 0}, {-1, 1}};
        for (int i = 0; i < 8; i++) {
            if ((mask & 1 << i) != 0) {
                int a = steps[i][0];
                int b = steps[i][1];
                there.put(new BlockPos(r[0] * a + u[0] * b, r[1] * a + u[1] * b, r[2] * a + u[2] * b), beside);
            }
        }
        baker.bake(state, around(there), net.minecraft.core.Direction.byName((String) side[0]), textures, quads);
        List<JsonArray> faces = faces(quads, side);
        return faces.isEmpty() ? null : new Side(textures, faces);
    }

    /** The side's faces if they lie on the block's boundary and share a tint, else none. */
    private static List<JsonArray> faces(JsonArray quads, Object[] side) {
        int[] out = (int[]) side[1];
        List<JsonArray> found = new ArrayList<>();
        for (JsonElement e : quads) {
            JsonArray quad = e.getAsJsonArray();
            if (quad.get(1).isJsonNull() || !quad.get(1).getAsString().equals(side[0])) {
                continue;
            }
            for (int i = 0; i < 4; i++) {
                if (Math.abs(along(quad, i, out) - 1) > 0.001f) {
                    return List.of();
                }
            }
            if (!found.isEmpty() && !quad.get(2).equals(found.get(0).get(2))) {
                return List.of();
            }
            found.add(quad);
        }
        return found;
    }

    /** How far a corner is along a direction, 0 to 1 across the block. */
    private static float along(JsonArray quad, int corner, int[] way) {
        float sum = 0.5f;
        for (int i = 0; i < 3; i++) {
            sum += way[i] * (quad.get(4 + corner * 3 + i).getAsFloat() - 0.5f);
        }
        return sum;
    }

    private static JsonArray whole(String texture, Object[] side, JsonArray like) {
        JsonArray quad = new JsonArray();
        quad.add(texture);
        quad.add((String) side[0]);
        quad.add(like.get(2));
        quad.add(like.get(3));
        int[] out = (int[]) side[1];
        int[] r = (int[]) side[2];
        int[] u = (int[]) side[3];
        int[][] corners = {{0, 1}, {0, 0}, {1, 0}, {1, 1}}; // counter-clockwise from outside: top left first
        for (int[] c : corners) {
            for (int i = 0; i < 3; i++) {
                quad.add(0.5f + out[i] * 0.5f + r[i] * (c[0] - 0.5f) + u[i] * (c[1] - 0.5f));
            }
        }
        for (int[] c : corners) {
            quad.add((float) c[0]);
            quad.add(1f - c[1]);
        }
        return quad;
    }

    /** The faces as one picture; empty without their textures. */
    private String picture(Side faces, Object[] side) {
        return made.computeIfAbsent(side[0] + faces.drawn(), look -> {
            try {
                String painted = paint(faces, side);
                return painted == null ? "" : painted;
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
    }

    private String paint(Side faces, Object[] side) throws IOException {
        float size = 16;
        List<BufferedImage> sources = new ArrayList<>();
        for (JsonArray quad : faces.quads) {
            BufferedImage source = source(faces.textures.get(quad.get(0).getAsString()).getAsString());
            if (source == null) {
                return null;
            }
            sources.add(source);
            float dots = 0;
            float length = 0;
            for (int i = 0; i < 2; i++) { // two edges from the first corner
                int to = i == 0 ? 1 : 3;
                float du = quad.get(16 + to * 2).getAsFloat() - quad.get(16).getAsFloat();
                float dv = quad.get(17 + to * 2).getAsFloat() - quad.get(17).getAsFloat();
                dots = Math.max(dots, Math.max(Math.abs(du), Math.abs(dv)) * source.getWidth());
                length = Math.max(length, Math.max(Math.abs(along(quad, to, (int[]) side[2]) - along(quad, 0, (int[]) side[2])),
                        Math.abs(along(quad, to, (int[]) side[3]) - along(quad, 0, (int[]) side[3]))));
            }
            size = Math.max(size, dots / Math.max(length, 0.01f));
        }
        int dots = Math.min(64, Integer.highestOneBit(Math.round(size) * 4 / 3)); // the nearest power of two
        BufferedImage out = new BufferedImage(dots, dots, BufferedImage.TYPE_INT_ARGB);
        for (int n = 0; n < sources.size(); n++) {
            draw(faces.quads.get(n), sources.get(n), side, out);
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(out, "png", bytes);
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    private static void draw(JsonArray quad, BufferedImage source, Object[] side, BufferedImage out) {
        float[][] c = new float[4][];
        for (int i = 0; i < 4; i++) {
            c[i] = new float[] {along(quad, i, (int[]) side[2]), 1 - along(quad, i, (int[]) side[3]),
                quad.get(16 + i * 2).getAsFloat(), quad.get(17 + i * 2).getAsFloat()};
        }
        float ax = c[1][0] - c[0][0];
        float ay = c[1][1] - c[0][1];
        float bx = c[3][0] - c[0][0];
        float by = c[3][1] - c[0][1];
        float det = ax * by - bx * ay;
        if (Math.abs(det) < 1e-6f) {
            return;
        }
        int width = source.getWidth();
        int height = Math.min(source.getHeight(), width); // a moving picture's first frame
        for (int y = 0; y < out.getHeight(); y++) {
            for (int x = 0; x < out.getWidth(); x++) {
                float px = (x + 0.5f) / out.getWidth() - c[0][0];
                float py = (y + 0.5f) / out.getHeight() - c[0][1];
                float a = (px * by - bx * py) / det;
                float b = (ax * py - px * ay) / det;
                if (a < 0 || a > 1 || b < 0 || b > 1) {
                    continue;
                }
                float u = c[0][2] + a * (c[1][2] - c[0][2]) + b * (c[3][2] - c[0][2]);
                float v = c[0][3] + a * (c[1][3] - c[0][3]) + b * (c[3][3] - c[0][3]);
                int over = source.getRGB(Math.max(0, Math.min(width - 1, (int) (u * width))), Math.max(0, Math.min(height - 1, (int) (v * height))));
                out.setRGB(x, y, over(over, out.getRGB(x, y)));
            }
        }
    }

    private static int over(int top, int under) {
        int a = top >>> 24;
        int b = (under >>> 24) * (255 - a) / 255;
        if (a == 255 || b == 0) {
            return a == 0 ? under : top;
        }
        int out = a + b << 24;
        for (int shift = 0; shift < 24; shift += 8) {
            out |= ((top >> shift & 255) * a + (under >> shift & 255) * b) / (a + b) << shift;
        }
        return out;
    }

    private synchronized BufferedImage source(String sprite) throws IOException {
        BufferedImage known = pictures.get(sprite);
        if (known == null && !pictures.containsKey(sprite)) {
            int at = sprite.indexOf(':');
            var file = assets.getResource(net.minecraft.resources.Identifier.fromNamespaceAndPath(sprite.substring(0, at), "textures/" + sprite.substring(at + 1) + ".png"));
            if (file.isPresent()) {
                try (var in = file.get().open()) {
                    known = ImageIO.read(in);
                }
            }
            pictures.put(sprite, known);
        }
        return known;
    }

    /** A world of these blocks alone; of the game's own kind in each version, so by what a method takes and answers. */
    private static net.minecraft.client.renderer.block.BlockAndTintGetter around(Map<BlockPos, BlockState> there) {
        var kind = net.minecraft.client.renderer.block.BlockAndTintGetter.class;
        return (net.minecraft.client.renderer.block.BlockAndTintGetter) Proxy.newProxyInstance(kind.getClassLoader(), new Class<?>[] {kind}, (self, method, given) -> {
            Class<?> answer = method.getReturnType();
            BlockPos at = given != null && given.length > 0 && given[0] instanceof BlockPos pos ? pos.immutable() : null;
            if (at != null && (answer == BlockState.class || answer == FluidState.class)) {
                BlockState state = there.getOrDefault(at, Blocks.AIR.defaultBlockState());
                return answer == BlockState.class ? state : state.getFluidState();
            }
            if (method.getDeclaringClass() == Object.class) {
                return method.getName().equals("equals") ? (Object) (self == given[0]) : method.getName().equals("hashCode") ? (Object) 0 : "blocks";
            }
            if (method.isDefault()) {
                return java.lang.reflect.InvocationHandler.invokeDefault(self, method, given);
            }
            return answer == int.class ? (Object) (given == null ? 0 : 15) : answer == float.class ? (Object) 1f : answer == boolean.class ? (Object) false : null;
        });
    }
}
