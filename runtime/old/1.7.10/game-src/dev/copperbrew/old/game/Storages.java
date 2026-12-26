package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.IInventory;
import net.minecraft.inventory.ISidedInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;

/**
 * Storage across engines: another engine's block, which reads here as bedrock, has a tile entity whose
 * inventories (one a side) are that block's own, so this engine's pipes and machines fill and empty it. The
 * owning engine's code does each change ({@link #answer}), so nothing is made or lost between the two.
 */
final class Storages {
    private Storages() {
    }

    // --- the owner's half ---

    /** Does {@code moves} at this engine's storage, says how much of {@code fits} would go in each slot, and what is in it then. */
    static void answer(BridgeWorld world, JsonObject request, JsonObject done, TileEntity entity) {
        int side = request.has("side") ? NAMES.indexOf(request.get("side").getAsString()) : -1;
        IInventory items = entity instanceof IInventory inventory ? inventory : null;
        boolean none = items == null;
        if (none) {
            done.addProperty("none", true);
            return;
        }
        int size = Math.min(side >= 0 && items instanceof ISidedInventory sided ? sided.getSlotsForFace(side).length : items.getSizeInventory(), 2048); // shortcut: a larger storage shows its first slots only, page them when one matters
        JsonArray left = new JsonArray();
        JsonArray taken = new JsonArray();
        for (JsonElement e : request.has("moves") ? request.getAsJsonArray("moves") : new JsonArray()) {
            JsonObject move = e.getAsJsonObject();
            int slot = move.get("slot").getAsInt();
            if (move.has("take")) {
                taken.add(slot < size ? text(extract(items, side, slot, move.get("take").getAsInt())) : JsonNull.INSTANCE);
                continue;
            }
            ItemStack rest = stack(move.get("put"));
            for (int i = -1; i < size && !Names.empty(rest); i++) {
                int into = i < 0 ? Math.min(slot, size - 1) : i;
                rest = insert(items, side, into, rest, false);
            }
            if (!Names.empty(rest)) {
                left.add(text(rest));
            }
        }
        done.add("left", left);
        done.add("taken", taken);
        if (request.has("fits")) {
            JsonArray room = new JsonArray();
            for (int into = 0; into < size; into++) {
                ItemStack rest = stack(request.get("fits"));
                int all = count(rest);
                room.add(new JsonPrimitive(all - count(insert(items, side, into, rest, true))));
            }
            done.add("room", room);
        }
        JsonArray slots = new JsonArray();
        JsonArray limits = new JsonArray();
        for (int i = 0; i < size; i++) {
            slots.add(text(items.getStackInSlot(at(items, side, i))));
            limits.add(new JsonPrimitive(items.getInventoryStackLimit()));
        }
        done.add("slots", slots);
        done.add("limits", limits);
    }

    private static int at(IInventory items, int side, int slot) {
        return side >= 0 && items instanceof ISidedInventory sided ? sided.getSlotsForFace(side)[slot] : slot;
    }

    /** What did not fit in the slot. */
    private static ItemStack insert(IInventory items, int side, int slot, ItemStack stack, boolean simulate) {
        int at = at(items, side, slot);
        ItemStack there = items.getStackInSlot(at);
        int room = Math.min(items.getInventoryStackLimit(), stack.getMaxStackSize()) - count(there);
        if (room <= 0 || !Names.empty(there) && !same(there, stack) || !items.isItemValidForSlot(at, stack)
                || side >= 0 && items instanceof ISidedInventory sided && !sided.canInsertItem(at, stack, side)) {
            return stack;
        }
        int moved = Math.min(room, stack.stackSize);
        if (!simulate) {
            items.setInventorySlotContents(at, some(stack, count(there) + moved));
            items.markDirty();
        }
        return moved == stack.stackSize ? null : some(stack, stack.stackSize - moved);
    }

    private static ItemStack extract(IInventory items, int side, int slot, int count) {
        int at = at(items, side, slot);
        ItemStack there = items.getStackInSlot(at);
        if (Names.empty(there) || side >= 0 && items instanceof ISidedInventory sided && !sided.canExtractItem(at, there, side)) {
            return null;
        }
        ItemStack taken = items.decrStackSize(at, Math.min(count, there.stackSize));
        items.markDirty();
        return taken;
    }

    private static JsonElement text(ItemStack stack) {
        return Names.empty(stack) ? JsonNull.INSTANCE : new JsonPrimitive(Snbt.write(Names.write(stack)));
    }

    private static ItemStack stack(JsonElement text) {
        return text.isJsonNull() ? null : Names.read(Snbt.parse(text.getAsString()));
    }

    private static boolean same(ItemStack a, ItemStack b) {
        return a.isItemEqual(b) && ItemStack.areItemStackTagsEqual(a, b);
    }

    private static int count(ItemStack stack) {
        return stack == null ? 0 : stack.stackSize;
    }

    private static ItemStack copy(ItemStack stack) {
        return stack == null ? null : stack.copy();
    }

    private static ItemStack some(ItemStack stack, int count) {
        ItemStack out = stack.copy();
        out.stackSize = count;
        return out;
    }

    private static final List<String> NAMES = java.util.Arrays.asList("down", "up", "north", "south", "west", "east");

    // --- the other engines' half ---

    /** One side of another engine's storage: what it held when last asked, and what this engine's code made of that. */
    static final class Face {
        private final Far far;
        private final int side;
        private final List<ItemStack> now = new ArrayList<>();
        private final List<ItemStack> was = new ArrayList<>();
        private final Map<String, int[]> room = new HashMap<>();
        private int limit = 64;
        private long asked;
        private JsonArray taken;

        Face(Far far, int side) {
            this.far = far;
            this.side = side;
        }

        private static JsonObject move(int slot, String what, JsonPrimitive value) {
            JsonObject move = new JsonObject();
            move.addProperty("slot", slot);
            move.add(what, value);
            return move;
        }

        /** Asks the owner, with changes to make first; false when it has no storage there (or nobody can be asked now). */
        private boolean read(JsonArray moves, String fits) {
            JsonObject question = Bridge.question(far.in, "storage");
            question.add("pos", Bridge.array(far.xCoord, far.yCoord, far.zCoord));
            if (side >= 0) {
                question.addProperty("side", NAMES.get(side));
            }
            if (moves != null) {
                question.add("moves", moves);
            }
            if (fits != null) {
                question.addProperty("fits", fits);
            }
            JsonObject answer = Bridge.ask(question);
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
                ItemStack stack = stack(slot);
                now.add(stack);
                was.add(copy(stack));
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
                far.in.spawnEntityInWorld(new EntityItem(far.in, far.xCoord + 0.5, far.yCoord + 1.2, far.zCoord + 0.5, stack(left)));
            }
            taken = answer.getAsJsonArray("taken");
            return true;
        }

        /** What it holds, no older than a tick. */
        private void fresh() {
            if (System.nanoTime() - asked > 40_000_000L && changes().size() == 0) {
                read(null, null);
            }
        }

        private JsonArray changes() {
            JsonArray moves = new JsonArray();
            for (int i = 0; i < now.size(); i++) {
                ItemStack a = was.get(i);
                ItemStack b = now.get(i);
                boolean same = !Names.empty(a) && !Names.empty(b) && same(a, b);
                int less = count(a) - (same ? count(b) : 0);
                int more = count(b) - (same ? count(a) : 0);
                if (less > 0) {
                    moves.add(move(i, "take", new JsonPrimitive(less)));
                }
                if (more > 0) {
                    moves.add(move(i, "put", (JsonPrimitive) text(some(b, more))));
                }
            }
            return moves;
        }

        public void markDirty() {
            JsonArray moves = changes();
            if (moves.size() > 0) {
                read(moves, null);
            }
        }

        public int getSizeInventory() {
            fresh();
            return now.size();
        }

        public ItemStack getStackInSlot(int slot) {
            fresh();
            return slot < now.size() ? now.get(slot) : null;
        }

        public ItemStack decrStackSize(int slot, int count) {
            JsonArray moves = changes();
            moves.add(move(slot, "take", new JsonPrimitive(count)));
            taken = null;
            if (!read(moves, null) || taken == null || taken.size() == 0) {
                return null;
            }
            return stack(taken.get(taken.size() - 1));
        }

        public void setInventorySlotContents(int slot, ItemStack stack) {
            if (slot < now.size()) {
                now.set(slot, stack);
            }
        }

        public int getInventoryStackLimit() {
            return limit;
        }

        public boolean isItemValidForSlot(int slot, ItemStack stack) {
            fresh();
            if (Names.empty(stack)) {
                return false;
            }
            String text = text(some(stack, 1)).getAsString();
            if (!room.containsKey(text)) {
                if (changes().size() > 0) { // what is under way here stays, only the room is asked
                    return slot < now.size() && (Names.empty(now.get(slot)) || same(now.get(slot), stack));
                }
                read(null, text);
            }
            int[] fit = room.get(text);
            return fit != null && slot < fit.length && fit[slot] > 0;
        }

    }

    /**
     * The tile entity standing for another engine's. This game asks sided inventories for a side's slots by
     * number: a side's are numbered from its own thousands, those of no side from 0.
     */
    static final class Far extends TileEntity implements ISidedInventory {
        private static final int EACH = 10_000;
        private final BridgeWorld in;
        private final Face[] faces = new Face[7];

        Far(BridgeWorld world, int x, int y, int z) {
            in = world;
            setWorldObj(world);
            xCoord = x;
            yCoord = y;
            zCoord = z;
        }

        private Face face(int side) {
            if (faces[side + 1] == null) {
                faces[side + 1] = new Face(this, side);
            }
            return faces[side + 1];
        }

        private Face of(int slot) {
            return face(slot / EACH - 1);
        }

        boolean there() {
            boolean there = false;
            for (int side = -1; side < 6; side++) {
                there = there || face(side).read(null, null);
            }
            return there;
        }

        void flush() {
            for (Face face : faces) {
                if (face != null) {
                    face.markDirty();
                }
            }
        }

        @Override
        public void markDirty() {
            flush();
        }

        @Override
        public int[] getSlotsForFace(int side) {
            int[] slots = new int[face(side).getSizeInventory()];
            for (int i = 0; i < slots.length; i++) {
                slots[i] = (side + 1) * EACH + i;
            }
            return slots;
        }

        @Override
        public boolean canInsertItem(int slot, ItemStack stack, int side) {
            return isItemValidForSlot(slot, stack);
        }

        @Override
        public boolean canExtractItem(int slot, ItemStack stack, int side) {
            return true; // the owner says when it is taken
        }

        @Override
        public int getSizeInventory() {
            return face(-1).getSizeInventory();
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            return of(slot).getStackInSlot(slot % EACH);
        }

        @Override
        public ItemStack decrStackSize(int slot, int count) {
            return of(slot).decrStackSize(slot % EACH, count);
        }

        @Override
        public ItemStack getStackInSlotOnClosing(int slot) {
            return null;
        }

        /** Sent at once: this game's code often says no more than this. */
        @Override
        public void setInventorySlotContents(int slot, ItemStack stack) {
            of(slot).setInventorySlotContents(slot % EACH, stack);
            of(slot).markDirty();
        }

        @Override
        public int getInventoryStackLimit() {
            return Math.max(1, java.util.Arrays.stream(faces).filter(java.util.Objects::nonNull).mapToInt(Face::getInventoryStackLimit).max().orElse(64));
        }

        @Override
        public boolean isItemValidForSlot(int slot, ItemStack stack) {
            return of(slot).isItemValidForSlot(slot % EACH, stack);
        }

        @Override
        public boolean isUseableByPlayer(EntityPlayer player) {
            return false; // its menu is its own engine's
        }

        @Override
        public void openChest() {
        }

        @Override
        public void closeChest() {
        }

        @Override
        public String getInventoryName() {
            return "container.chest";
        }

        @Override
        public boolean isCustomInventoryName() {
            return false;
        }
    }

    // --- a world's ---

    private static final Map<Long, Far> FARS = new HashMap<>();
    /** Where there is none, and until when that is believed. */
    private static final Map<Long, Long> NONE = new HashMap<>();
    private static BridgeWorld where;

    /** The storage of another engine's block at a place, which reads as bedrock; null where it has none. */
    static TileEntity at(BridgeWorld world, int x, int y, int z) {
        if (Bridge.alone() || Generation.writes != null || Bridge.HELPER) {
            return null;
        }
        if (where != world) {
            flush();
            FARS.clear();
            NONE.clear();
            where = world;
        }
        long key = (long) (x & 0x3FFFFFF) << 38 | (long) (z & 0x3FFFFFF) << 12 | y & 0xFFF;
        Far far = FARS.get(key);
        if (far != null) {
            return far;
        }
        Long until = NONE.get(key);
        if (until != null && until > System.nanoTime()) {
            return null;
        }
        far = new Far(world, x, y, z);
        if (!far.there()) {
            if (NONE.size() > 4096) {
                NONE.clear();
            }
            NONE.put(key, System.nanoTime() + 2_000_000_000L);
            return null;
        }
        FARS.put(key, far);
        return far;
    }

    /** Something at that place may have changed: it is asked again. */
    static void gone(int x, int y, int z) {
        FARS.remove((long) (x & 0x3FFFFFF) << 38 | (long) (z & 0x3FFFFFF) << 12 | y & 0xFFF);
        NONE.remove((long) (x & 0x3FFFFFF) << 38 | (long) (z & 0x3FFFFFF) << 12 | y & 0xFFF);
    }

    /** What code left changed without a word, sent on at a request's end. */
    static void flush() {
        for (Far far : new ArrayList<>(FARS.values())) {
            far.flush();
        }
    }
}
