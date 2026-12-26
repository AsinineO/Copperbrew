package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Storage across engines: another engine's block, which reads here as bedrock, has a block entity whose
 * containers (one a side) are that block's own, so this engine's pipes and machines fill and empty it. The
 * owning engine's code does each change ({@link #answer}), so nothing is made or lost between the two.
 */
final class Storages {
    private Storages() {
    }

    /** What a loader's own item storage of a block does; {@code insert} answers with what did not fit. */
    interface Items {
        int size();

        ItemStack get(int slot);

        int limit(int slot);

        ItemStack insert(int slot, ItemStack stack, boolean simulate);

        ItemStack extract(int slot, int count);
    }

    // --- the owner's half ---

    /** Does {@code moves} at this engine's storage, says how much of {@code fits} would go in each slot, and what is in it then. */
    static void answer(BridgeLevel level, JsonObject request, JsonObject done) {
        BlockPos pos = Bridge.pos(request.getAsJsonArray("pos"));
        Direction side = request.has("side") ? Direction.byName(request.get("side").getAsString()) : null;
        BlockEntity entity = level.getBlockEntity(pos);
        Items items = BridgeNetworking.get().items(level, pos, level.getBlockState(pos), entity, side);
        if (items == null && entity instanceof Container container) {
            items = new OfContainer(container, side);
        }
        if (items == null) {
            done.addProperty("none", true);
            return;
        }
        int size = Math.min(items.size(), 2048); // shortcut: a larger storage shows its first slots only, page them when one matters
        JsonArray left = new JsonArray();
        JsonArray taken = new JsonArray();
        for (JsonElement e : request.has("moves") ? request.getAsJsonArray("moves") : new JsonArray()) {
            JsonObject move = e.getAsJsonObject();
            int slot = move.get("slot").getAsInt();
            if (move.has("take")) {
                taken.add(slot < size ? text(items.extract(slot, move.get("take").getAsInt())) : JsonNull.INSTANCE);
                continue;
            }
            ItemStack rest = BridgePlayer.decode(move.get("put").getAsString());
            for (int i = -1; i < size && !rest.isEmpty(); i++) {
                rest = items.insert(i < 0 ? Math.min(slot, size - 1) : i, rest, false);
            }
            if (!rest.isEmpty()) {
                left.add(text(rest));
            }
        }
        done.add("left", left);
        done.add("taken", taken);
        if (request.has("fits")) {
            ItemStack stack = BridgePlayer.decode(request.get("fits").getAsString());
            JsonArray room = new JsonArray();
            for (int i = 0; i < size; i++) {
                room.add(stack.getCount() - items.insert(i, stack.copy(), true).getCount());
            }
            done.add("room", room);
        }
        JsonArray slots = new JsonArray();
        JsonArray limits = new JsonArray();
        for (int i = 0; i < size; i++) {
            slots.add(text(items.get(i)));
            limits.add(items.limit(i));
        }
        done.add("slots", slots);
        done.add("limits", limits);
    }

    private static JsonElement text(ItemStack stack) {
        String text = BridgePlayer.encode(stack);
        return text == null ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(text);
    }

    private static boolean same(ItemStack a, ItemStack b) {
        return ItemStack.isSameItemSameComponents(a, b);
    }

    /** Minecraft's own kind of storage, as a hopper uses it. */
    private record OfContainer(Container container, Direction side) implements Items {
        private int at(int slot) {
            return side != null && container instanceof net.minecraft.world.WorldlyContainer worldly ? worldly.getSlotsForFace(side)[slot] : slot;
        }

        @Override
        public int size() {
            return side != null && container instanceof net.minecraft.world.WorldlyContainer worldly
                    ? worldly.getSlotsForFace(side).length : container.getContainerSize();
        }

        @Override
        public ItemStack get(int slot) {
            return container.getItem(at(slot));
        }

        @Override
        public int limit(int slot) {
            return container.getMaxStackSize();
        }

        @Override
        public ItemStack insert(int slot, ItemStack stack, boolean simulate) {
            int at = at(slot);
            ItemStack there = container.getItem(at);
            int room = Math.min(container.getMaxStackSize(), stack.getMaxStackSize()) - there.getCount();
            if (room <= 0 || !there.isEmpty() && !same(there, stack) || !container.canPlaceItem(at, stack)
                    || side != null && container instanceof net.minecraft.world.WorldlyContainer worldly && !worldly.canPlaceItemThroughFace(at, stack, side)) {
                return stack;
            }
            int moved = Math.min(room, stack.getCount());
            if (!simulate) {
                ItemStack now = stack.copy();
                now.setCount(there.getCount() + moved);
                container.setItem(at, now);
                container.setChanged();
            }
            ItemStack rest = stack.copy();
            rest.shrink(moved);
            return rest;
        }

        @Override
        public ItemStack extract(int slot, int count) {
            int at = at(slot);
            if (side != null && container instanceof net.minecraft.world.WorldlyContainer worldly && !worldly.canTakeItemThroughFace(at, container.getItem(at), side)) {
                return ItemStack.EMPTY;
            }
            ItemStack taken = container.removeItem(at, count);
            container.setChanged();
            return taken;
        }
    }

    // --- the other engines' half ---

    /** The block entity standing for another engine's; itself the container seen from no side. */
    static final class Far extends BlockEntity implements Container {
        private final Bridge bridge;
        private final Face[] faces = new Face[7];

        Far(Bridge bridge, BlockPos pos, BlockState state) {
            super(BlockEntityTypes.BARREL, pos, state);
            this.bridge = bridge;
        }

        // Not marked @Override: older games do not check it.
        public boolean isValidBlockState(BlockState state) {
            return true;
        }

        Face face(Direction side) {
            int i = side == null ? 6 : side.ordinal();
            if (faces[i] == null) {
                faces[i] = new Face(this, side);
            }
            return faces[i];
        }

        boolean there() {
            return face(null).read(null, null) || Arrays.stream(Direction.values()).anyMatch(side -> face(side).read(null, null));
        }

        void flush() {
            for (Face face : faces) {
                if (face != null) {
                    face.setChanged();
                }
            }
        }

        @Override
        public void setChanged() {
            face(null).setChanged();
        }

        @Override
        public int getContainerSize() {
            return face(null).getContainerSize();
        }

        @Override
        public boolean isEmpty() {
            return face(null).isEmpty();
        }

        @Override
        public ItemStack getItem(int slot) {
            return face(null).getItem(slot);
        }

        @Override
        public ItemStack removeItem(int slot, int count) {
            return face(null).removeItem(slot, count);
        }

        @Override
        public ItemStack removeItemNoUpdate(int slot) {
            return face(null).removeItemNoUpdate(slot);
        }

        @Override
        public void setItem(int slot, ItemStack stack) {
            face(null).setItem(slot, stack);
        }

        @Override
        public int getMaxStackSize() {
            return face(null).getMaxStackSize();
        }

        @Override
        public boolean canPlaceItem(int slot, ItemStack stack) {
            return face(null).canPlaceItem(slot, stack);
        }

        @Override
        public boolean stillValid(Player player) {
            return false; // its menu is its own engine's
        }

        @Override
        public void clearContent() {
            face(null).clearContent();
        }
    }

    /** One side of another engine's storage: what it held when last asked, and what this engine's code made of that. */
    static final class Face implements Container {
        private final Far far;
        private final Direction side;
        private final List<ItemStack> now = new ArrayList<>();
        private final List<ItemStack> was = new ArrayList<>();
        private final Map<String, int[]> room = new HashMap<>();
        private int limit = 64;
        private long asked;

        Face(Far far, Direction side) {
            this.far = far;
            this.side = side;
        }

        private static JsonObject move(int slot, String what, Object value) {
            JsonObject move = new JsonObject();
            move.addProperty("slot", slot);
            if (value instanceof Integer count) {
                move.addProperty(what, count);
            } else {
                move.addProperty(what, (String) value);
            }
            return move;
        }

        /** Asks the owner, with changes to make first; false when it has no storage there (or nobody can be asked now). */
        private boolean read(JsonArray moves, String fits) {
            JsonObject answer = far.bridge.storage(far.getLevel(), far.getBlockPos(), side, moves, fits);
            if (answer.has("busy")) {
                return !was.isEmpty();
            }
            asked = System.nanoTime();
            now.clear();
            was.clear();
            if (moves != null || fits == null) {
                room.clear();
            }
            if (!answer.has("slots")) {
                return false;
            }
            for (JsonElement slot : answer.getAsJsonArray("slots")) {
                ItemStack stack = slot.isJsonNull() ? ItemStack.EMPTY : BridgePlayer.decode(slot.getAsString());
                now.add(stack);
                was.add(stack.copy());
            }
            limit = 1;
            for (JsonElement each : answer.getAsJsonArray("limits")) {
                limit = Math.max(limit, each.getAsInt());
            }
            if (fits != null) {
                JsonArray each = answer.getAsJsonArray("room");
                int[] fit = new int[each.size()];
                for (int i = 0; i < fit.length; i++) {
                    fit[i] = each.get(i).getAsInt();
                }
                room.put(fits, fit);
            }
            for (JsonElement left : answer.getAsJsonArray("left")) {
                // The owner took less than it had room for when asked: it lies there, as where a pipe is full.
                Block.popResource(far.getLevel(), far.getBlockPos(), BridgePlayer.decode(left.getAsString()));
            }
            taken = answer.getAsJsonArray("taken");
            return true;
        }

        private JsonArray taken;

        /** What it holds, no older than a tick. */
        private void fresh() {
            if (System.nanoTime() - asked > 40_000_000L && changes().isEmpty()) {
                read(null, null);
            }
        }

        private JsonArray changes() {
            JsonArray moves = new JsonArray();
            for (int i = 0; i < now.size(); i++) {
                ItemStack a = was.get(i);
                ItemStack b = now.get(i);
                boolean same = !a.isEmpty() && !b.isEmpty() && same(a, b);
                int less = a.getCount() - (same ? b.getCount() : 0);
                int more = b.getCount() - (same ? a.getCount() : 0);
                if (less > 0 && !a.isEmpty()) {
                    moves.add(move(i, "take", less));
                }
                if (more > 0 && !b.isEmpty()) {
                    ItemStack put = b.copy();
                    put.setCount(more);
                    moves.add(move(i, "put", BridgePlayer.encode(put)));
                }
            }
            return moves;
        }

        @Override
        public void setChanged() {
            JsonArray moves = changes();
            if (!moves.isEmpty()) {
                read(moves, null);
            }
        }

        @Override
        public int getContainerSize() {
            fresh();
            return now.size();
        }

        @Override
        public boolean isEmpty() {
            fresh();
            return now.stream().allMatch(ItemStack::isEmpty);
        }

        @Override
        public ItemStack getItem(int slot) {
            fresh();
            return slot < now.size() ? now.get(slot) : ItemStack.EMPTY;
        }

        @Override
        public ItemStack removeItem(int slot, int count) {
            JsonArray moves = changes();
            moves.add(move(slot, "take", count));
            taken = null;
            if (!read(moves, null) || taken == null || taken.isEmpty()) {
                return ItemStack.EMPTY;
            }
            JsonElement got = taken.get(taken.size() - 1);
            return got.isJsonNull() ? ItemStack.EMPTY : BridgePlayer.decode(got.getAsString());
        }

        @Override
        public ItemStack removeItemNoUpdate(int slot) {
            return removeItem(slot, Integer.MAX_VALUE);
        }

        @Override
        public void setItem(int slot, ItemStack stack) {
            if (slot < now.size()) {
                now.set(slot, stack);
            }
        }

        @Override
        public int getMaxStackSize() {
            return limit;
        }

        @Override
        public boolean canPlaceItem(int slot, ItemStack stack) {
            fresh();
            ItemStack one = stack.copy();
            one.setCount(1);
            String text = BridgePlayer.encode(one);
            if (text == null) {
                return false;
            }
            if (!room.containsKey(text)) {
                JsonArray moves = changes(); // what is under way here stays, only the room is asked
                if (!moves.isEmpty()) {
                    return slot < now.size() && (now.get(slot).isEmpty() || same(now.get(slot), stack));
                }
                read(null, text);
            }
            int[] fit = room.get(text);
            return fit != null && slot < fit.length && fit[slot] > 0;
        }

        @Override
        public boolean stillValid(Player player) {
            return false;
        }

        @Override
        public void clearContent() {
            for (int i = 0; i < now.size(); i++) {
                now.set(i, ItemStack.EMPTY);
            }
            setChanged();
        }
    }

    // --- a level's ---

    private static final Map<BlockPos, Far> FAR = new HashMap<>();
    /** Where there is none, and until when that is believed. */
    private static final Map<BlockPos, Long> NONE = new HashMap<>();
    private static net.minecraft.world.level.Level where;

    /** The storage of another engine's block at {@code pos}, which reads as bedrock; null where it has none. */
    static BlockEntity at(BridgeLevel level, Bridge bridge, BlockPos pos, BlockState state) {
        if (Bridge.HELPER) {
            return null;
        }
        if (where != level) { // one level is asked about at a time, but for a portal's far side
            flush();
            FAR.clear();
            NONE.clear();
            where = level;
        }
        Far far = FAR.get(pos);
        if (far != null) {
            return far;
        }
        Long until = NONE.get(pos);
        if (until != null && until > System.nanoTime()) {
            return null;
        }
        far = new Far(bridge, pos, state);
        far.setLevel(level);
        if (!far.there()) {
            if (NONE.size() > 4096) {
                NONE.clear();
            }
            NONE.put(pos, System.nanoTime() + 2_000_000_000L);
            return null;
        }
        FAR.put(pos, far);
        return far;
    }

    /** The block at {@code pos} is no longer another engine's, or something beside it changed. */
    static void gone(BlockPos pos) {
        boolean known = NONE.remove(pos) != null | FAR.remove(pos) != null;
        if (known && where instanceof net.minecraft.server.level.ServerLevel level) {
            BridgeNetworking.get().storageMoved(level, pos);
        }
    }

    /** What code left changed without a word, sent on at a request's end. */
    static void flush() {
        for (Far far : List.copyOf(FAR.values())) {
            far.flush();
        }
    }
}
