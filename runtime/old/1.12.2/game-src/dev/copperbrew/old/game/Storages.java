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
import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.IInventory;
import net.minecraft.inventory.ISidedInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.wrapper.InvWrapper;
import net.minecraftforge.items.wrapper.SidedInvWrapper;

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
        EnumFacing side = request.has("side") ? EnumFacing.byName(request.get("side").getAsString()) : null;
        IItemHandler items = entity == null ? null : entity.getCapability(CapabilityItemHandler.ITEM_HANDLER_CAPABILITY, side);
        if (items == null && entity instanceof IInventory inventory) {
            items = side != null && inventory instanceof ISidedInventory sided ? new SidedInvWrapper(sided, side) : new InvWrapper(inventory);
        }
        boolean none = items == null;
        if (none) {
            done.addProperty("none", true);
            return;
        }
        int size = Math.min(items.getSlots(), 2048); // shortcut: a larger storage shows its first slots only, page them when one matters
        JsonArray left = new JsonArray();
        JsonArray taken = new JsonArray();
        for (JsonElement e : request.has("moves") ? request.getAsJsonArray("moves") : new JsonArray()) {
            JsonObject move = e.getAsJsonObject();
            int slot = move.get("slot").getAsInt();
            if (move.has("take")) {
                taken.add(slot < size ? text(items.extractItem(slot, move.get("take").getAsInt(), false)) : JsonNull.INSTANCE);
                continue;
            }
            ItemStack rest = stack(move.get("put"));
            for (int i = -1; i < size && !rest.isEmpty(); i++) {
                int into = i < 0 ? Math.min(slot, size - 1) : i;
                rest = items.insertItem(into, rest, false);
            }
            if (!rest.isEmpty()) {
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
                room.add(new JsonPrimitive(all - count(items.insertItem(into, rest, true))));
            }
            done.add("room", room);
        }
        JsonArray slots = new JsonArray();
        JsonArray limits = new JsonArray();
        for (int i = 0; i < size; i++) {
            slots.add(text(items.getStackInSlot(i)));
            limits.add(new JsonPrimitive(items.getSlotLimit(i)));
        }
        done.add("slots", slots);
        done.add("limits", limits);
    }

    private static JsonElement text(ItemStack stack) {
        return stack.isEmpty() ? JsonNull.INSTANCE : new JsonPrimitive(Names.write(stack).toString());
    }

    private static ItemStack stack(JsonElement text) {
        return text.isJsonNull() ? ItemStack.EMPTY : Names.read(Names.parse(text.getAsString()));
    }

    private static boolean same(ItemStack a, ItemStack b) {
        return ItemStack.areItemsEqual(a, b) && ItemStack.areItemStackTagsEqual(a, b);
    }

    private static int count(ItemStack stack) {
        return stack.getCount();
    }

    private static ItemStack copy(ItemStack stack) {
        return stack.copy();
    }

    private static ItemStack some(ItemStack stack, int count) {
        ItemStack out = stack.copy();
        out.setCount(count);
        return out;
    }

    // --- the other engines' half ---

    /** One side of another engine's storage: what it held when last asked, and what this engine's code made of that. */
    static final class Face implements IInventory {
        private final Far far;
        private final EnumFacing side;
        private final List<ItemStack> now = new ArrayList<>();
        private final List<ItemStack> was = new ArrayList<>();
        private final Map<String, int[]> room = new HashMap<>();
        private int limit = 64;
        private long asked;
        private JsonArray taken;

        Face(Far far, EnumFacing side) {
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
            question.add("pos", Ops.array(far.getPos()));
            if (side != null) {
                question.addProperty("side", side.getName());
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
                Block.spawnAsEntity(far.in, far.getPos(), stack(left));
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
                boolean same = !a.isEmpty() && !b.isEmpty() && same(a, b);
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

        @Override
        public void markDirty() {
            JsonArray moves = changes();
            if (moves.size() > 0) {
                read(moves, null);
            }
        }

        @Override
        public int getSizeInventory() {
            fresh();
            return now.size();
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            fresh();
            return slot < now.size() ? now.get(slot) : ItemStack.EMPTY;
        }

        @Override
        public ItemStack decrStackSize(int slot, int count) {
            JsonArray moves = changes();
            moves.add(move(slot, "take", new JsonPrimitive(count)));
            taken = null;
            if (!read(moves, null) || taken == null || taken.size() == 0) {
                return ItemStack.EMPTY;
            }
            return stack(taken.get(taken.size() - 1));
        }

        @Override
        public void setInventorySlotContents(int slot, ItemStack stack) {
            if (slot < now.size()) {
                now.set(slot, stack);
            }
        }

        @Override
        public int getInventoryStackLimit() {
            return limit;
        }

        @Override
        public boolean isItemValidForSlot(int slot, ItemStack stack) {
            fresh();
            if (stack.isEmpty()) {
                return false;
            }
            String text = text(some(stack, 1)).getAsString();
            if (!room.containsKey(text)) {
                if (changes().size() > 0) { // what is under way here stays, only the room is asked
                    return slot < now.size() && (now.get(slot).isEmpty() || same(now.get(slot), stack));
                }
                read(null, text);
            }
            int[] fit = room.get(text);
            return fit != null && slot < fit.length && fit[slot] > 0;
        }

        @Override
        public boolean isEmpty() {
            fresh();
            return now.stream().allMatch(ItemStack::isEmpty);
        }

        @Override
        public ItemStack removeStackFromSlot(int slot) {
            return decrStackSize(slot, Integer.MAX_VALUE);
        }

        @Override
        public boolean isUsableByPlayer(EntityPlayer player) {
            return false; // its menu is its own engine's
        }

        @Override
        public void openInventory(EntityPlayer player) {
        }

        @Override
        public void closeInventory(EntityPlayer player) {
        }

        @Override
        public int getField(int id) {
            return 0;
        }

        @Override
        public void setField(int id, int value) {
        }

        @Override
        public int getFieldCount() {
            return 0;
        }

        @Override
        public void clear() {
            now.replaceAll(stack -> ItemStack.EMPTY);
            markDirty();
        }

        @Override
        public String getName() {
            return "container.chest";
        }

        @Override
        public boolean hasCustomName() {
            return false;
        }

        @Override
        public net.minecraft.util.text.ITextComponent getDisplayName() {
            return new net.minecraft.util.text.TextComponentTranslation(getName());
        }
    }

    /** The tile entity standing for another engine's. */
    static final class Far extends TileEntity {
        private final BridgeWorld in;
        private final Face[] faces = new Face[7];

        Far(BridgeWorld world, BlockPos pos) {
            in = world;
            setWorld(world);
            setPos(pos.toImmutable());
        }

        private Face face(EnumFacing side) {
            int i = side == null ? 6 : side.ordinal();
            if (faces[i] == null) {
                faces[i] = new Face(this, side);
            }
            return faces[i];
        }

        boolean there() {
            boolean there = face(null).read(null, null);
            for (EnumFacing side : EnumFacing.values()) {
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
        public boolean hasCapability(Capability<?> kind, EnumFacing side) {
            return kind == CapabilityItemHandler.ITEM_HANDLER_CAPABILITY || super.hasCapability(kind, side);
        }

        @Override
        public <T> T getCapability(Capability<T> kind, EnumFacing side) {
            return kind == CapabilityItemHandler.ITEM_HANDLER_CAPABILITY
                    ? CapabilityItemHandler.ITEM_HANDLER_CAPABILITY.cast(new InvWrapper(face(side))) : super.getCapability(kind, side);
        }
    }

    // --- a world's ---

    private static final Map<Long, Far> FARS = new HashMap<>();
    /** Where there is none, and until when that is believed. */
    private static final Map<Long, Long> NONE = new HashMap<>();
    private static BridgeWorld where;

    /** The storage of another engine's block at a place, which reads as bedrock; null where it has none. */
    static TileEntity at(BridgeWorld world, BlockPos pos) {
        if (Bridge.alone() || Generation.writes != null || Bridge.HELPER) {
            return null;
        }
        if (where != world) {
            flush();
            FARS.clear();
            NONE.clear();
            where = world;
        }
        long key = pos.toLong();
        Far far = FARS.get(key);
        if (far != null) {
            return far;
        }
        Long until = NONE.get(key);
        if (until != null && until > System.nanoTime()) {
            return null;
        }
        far = new Far(world, pos);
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
    static void gone(BlockPos pos) {
        FARS.remove(pos.toLong());
        NONE.remove(pos.toLong());
    }

    /** What code left changed without a word, sent on at a request's end. */
    static void flush() {
        for (Far far : new ArrayList<>(FARS.values())) {
            far.flush();
        }
    }
}
