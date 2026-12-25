package dev.copperbrew.later;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.datafixers.DSL;
import com.mojang.serialization.Dynamic;
import com.mojang.serialization.JsonOps;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.TagParser;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.BlockStateData;
import net.minecraft.util.datafix.fixes.References;

/**
 * Items, block states and names of an older Minecraft as 26.3 writes them, by 26.3's own code for
 * opening old worlds. Runs in a class loader of its own beside the older game, which talks to it in
 * text only ({@code dev.copperbrew.fabric.game.Later}).
 */
public final class Fixes {
    private static final int NOW;

    static {
        SharedConstants.tryDetectVersion();
        NOW = SharedConstants.getCurrentVersion().dataVersion().version();
    }

    private Fixes() {
    }

    private static <T> T fixed(DSL.TypeReference type, Dynamic<T> value, int from) {
        return DataFixers.getDataFixer().update(type, value, from, NOW).getValue();
    }

    /** A stack, block state or block entity ("ITEM_STACK", "BLOCK_STATE", "BLOCK_ENTITY"), as SNBT both ways. */
    public static String snbt(String type, String snbt, int from) throws Exception {
        CompoundTag tag = TagParser.parseCompoundFully(snbt);
        return fixed(type(type), new Dynamic<>(NbtOps.INSTANCE, (net.minecraft.nbt.Tag) tag), from).toString();
    }

    /** The same for JSON. */
    public static String json(String type, String json, int from) {
        JsonElement value = JsonParser.parseString(json);
        if (type.equals("BLOCK_NUMBER")) { // a block's number times 16 and its metadata, before 1.8 named them
            value = BlockStateData.getTag(value.getAsInt()).convert(JsonOps.INSTANCE).getValue();
            type = "BLOCK_STATE";
            from = 1451;
        }
        if (type.equals("BLOCK_STATE") && from < 1451) { // the upgrader does this one for whole chunks only
            @SuppressWarnings("unchecked")
            var now = (Dynamic<JsonElement>) BlockStateData.upgradeBlockStateTag(new Dynamic<>(JsonOps.INSTANCE, value));
            String name = now.get("Name").asString("");
            if (now.getValue().equals(value) && !BlockStateData.upgradeBlock(name).equals(name)) { // a state it has no entry for
                now = now.set("Name", now.createString(BlockStateData.upgradeBlock(name))).remove("Properties");
            }
            value = now.getValue();
            from = 1451;
        }
        return fixed(type(type), new Dynamic<>(JsonOps.INSTANCE, value), from).toString();
    }

    /** For a game whose Java is too old to load this: a line of name, type, version and text (tabs between) asks, one line answers. */
    public static void main(String[] args) throws Exception {
        var in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8));
        var out = new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), false, java.nio.charset.StandardCharsets.UTF_8);
        System.setOut(System.err);
        for (String line; (line = in.readLine()) != null; ) {
            String[] ask = line.split("\t", 4);
            String answer;
            try {
                String text = ask[3].translateEscapes();
                answer = "+" + (ask[0].equals("snbt") ? snbt(ask[1], text, Integer.parseInt(ask[2])) : json(ask[1], text, Integer.parseInt(ask[2])));
            } catch (Exception | LinkageError e) {
                answer = "-" + e;
            }
            out.print(answer.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r") + "\n");
            out.flush();
        }
    }

    private static DSL.TypeReference type(String name) {
        return switch (name) {
            case "ITEM_STACK" -> References.ITEM_STACK;
            case "ENTITY" -> References.ENTITY;
            case "BLOCK_STATE" -> References.BLOCK_STATE;
            case "BLOCK_ENTITY" -> References.BLOCK_ENTITY;
            case "ITEM_NAME" -> References.ITEM_NAME;
            case "BLOCK_NAME" -> References.BLOCK_NAME;
            default -> throw new IllegalArgumentException(name);
        };
    }
}
