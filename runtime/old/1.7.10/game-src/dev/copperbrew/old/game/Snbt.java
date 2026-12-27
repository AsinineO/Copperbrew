package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagByte;
import net.minecraft.nbt.NBTTagByteArray;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagDouble;
import net.minecraft.nbt.NBTTagFloat;
import net.minecraft.nbt.NBTTagInt;
import net.minecraft.nbt.NBTTagIntArray;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagLong;
import net.minecraft.nbt.NBTTagShort;
import net.minecraft.nbt.NBTTagString;

/** NBT as 26.3's text and as JSON that keeps its types; this game's own text can not be read back. */
final class Snbt {
    private final String in;
    private int at;

    private Snbt(String in) {
        this.in = in;
    }

    // --- writing ---

    static String write(NBTBase tag) {
        StringBuilder out = new StringBuilder();
        write(tag, out);
        return out.toString();
    }

    private static void quoted(String text, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                out.append("\\n");
            } else {
                out.append(c == '"' || c == '\\' ? "\\" : "").append(c);
            }
        }
        out.append('"');
    }

    private static void write(NBTBase tag, StringBuilder out) {
        if (tag instanceof NBTTagCompound c) {
            char next = '{';
            for (Object key : new TreeSet<Object>(c.getKeySet())) { // in one order: texts are compared
                quoted((String) key, out.append(next));
                write(c.getTag((String) key), out.append(':'));
                next = ',';
            }
            out.append(next == '{' ? "{}" : "}");
        } else if (tag instanceof NBTTagList l) {
            out.append('[');
            for (int i = 0; i < l.tagCount(); i++) {
                write((NBTBase) l.tagList.get(i), i == 0 ? out : out.append(','));
            }
            out.append(']');
        } else if (tag instanceof NBTTagString s) {
            quoted(s.getString(), out);
        } else if (tag instanceof NBTTagByte n) {
            out.append(n.getByte()).append('b');
        } else if (tag instanceof NBTTagShort n) {
            out.append(n.getShort()).append('s');
        } else if (tag instanceof NBTTagInt n) {
            out.append(n.getInt());
        } else if (tag instanceof NBTTagLong n) {
            out.append(n.getLong()).append('L');
        } else if (tag instanceof NBTTagFloat n) {
            out.append(finite(n.getFloat())).append('f');
        } else if (tag instanceof NBTTagDouble n) {
            out.append(finite(n.getDouble())).append('d');
        } else if (tag instanceof NBTTagByteArray b) {
            out.append("[B;");
            byte[] all = b.getByteArray();
            for (int i = 0; i < all.length; i++) {
                out.append(i == 0 ? "" : ",").append(all[i]).append('b');
            }
            out.append(']');
        } else if (tag instanceof NBTTagIntArray b) {
            out.append("[I;");
            int[] all = b.getIntArray();
            for (int i = 0; i < all.length; i++) {
                out.append(i == 0 ? "" : ",").append(all[i]);
            }
            out.append(']');
        } else {
            throw new IllegalArgumentException("a tag of kind " + tag);
        }
    }

    private static double finite(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? 0 : v;
    }

    // --- reading ---

    static NBTTagCompound parse(String text) {
        Snbt from = new Snbt(text);
        NBTBase all = from.value();
        from.space();
        if (!(all instanceof NBTTagCompound) || from.at != text.length()) {
            throw new IllegalArgumentException(text);
        }
        return (NBTTagCompound) all;
    }

    private void space() {
        while (at < in.length() && Character.isWhitespace(in.charAt(at))) {
            at++;
        }
    }

    private boolean next(char c) {
        space();
        if (at < in.length() && in.charAt(at) == c) {
            at++;
            return true;
        }
        return false;
    }

    private void need(char c) {
        if (!next(c)) {
            throw new IllegalArgumentException("no " + c + " at " + at + " of " + in);
        }
    }

    private String word() {
        space();
        char quote = at < in.length() ? in.charAt(at) : 0;
        StringBuilder out = new StringBuilder();
        if (quote == '"' || quote == '\'') {
            at++;
            while (in.charAt(at) != quote) {
                char c = in.charAt(at++);
                if (c == '\\') {
                    c = in.charAt(at++);
                    int length = c == 'x' ? 2 : c == 'u' ? 4 : c == 'U' ? 8 : 0;
                    if (length > 0) {
                        out.appendCodePoint(Integer.parseInt(in.substring(at, at + length), 16));
                        at += length;
                        continue;
                    }
                    c = c == 'n' ? '\n' : c == 't' ? '\t' : c == 'r' ? '\r' : c == 's' ? ' ' : c == 'b' ? '\b' : c == 'f' ? '\f' : c;
                }
                out.append(c);
            }
            at++;
            return out.toString();
        }
        while (at < in.length() && (Character.isLetterOrDigit(in.charAt(at)) || "_-.+".indexOf(in.charAt(at)) >= 0)) {
            out.append(in.charAt(at++));
        }
        if (out.length() == 0) {
            throw new IllegalArgumentException("no value at " + at + " of " + in);
        }
        return out.toString();
    }

    private NBTBase value() {
        if (next('{')) {
            NBTTagCompound out = new NBTTagCompound();
            while (!next('}')) {
                String key = word();
                need(':');
                out.setTag(key, value());
                next(',');
            }
            return out;
        }
        if (next('[')) {
            char kind = at + 1 < in.length() && in.charAt(at + 1) == ';' ? in.charAt(at) : 0;
            at += kind == 0 ? 0 : 2;
            List<NBTBase> all = new ArrayList<>();
            while (!next(']')) {
                all.add(value());
                next(',');
            }
            return kind == 0 ? list(all) : array(kind, all);
        }
        space();
        boolean text = in.charAt(at) == '"' || in.charAt(at) == '\'';
        String word = word();
        NBTBase number = text ? null : number(word);
        return number == null ? new NBTTagString(word) : number;
    }

    private static NBTBase number(String word) {
        if (word.equals("true") || word.equals("false")) {
            return new NBTTagByte((byte) (word.equals("true") ? 1 : 0));
        }
        if (!word.matches("[-+]?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d+)?[bBsSlLfFdD]?")) {
            return null;
        }
        char kind = Character.toLowerCase(word.charAt(word.length() - 1));
        String plain = Character.isLetter(kind) ? word.substring(0, word.length() - 1) : word;
        return switch (kind) {
            case 'b' -> new NBTTagByte((byte) Integer.parseInt(plain));
            case 's' -> new NBTTagShort((short) Integer.parseInt(plain));
            case 'l' -> new NBTTagLong(Long.parseLong(plain));
            case 'f' -> new NBTTagFloat(Float.parseFloat(plain));
            case 'd' -> new NBTTagDouble(Double.parseDouble(plain));
            default -> plain.matches("[-+]?\\d+") ? new NBTTagInt(Integer.parseInt(plain)) : new NBTTagDouble(Double.parseDouble(plain));
        };
    }

    private static NBTBase array(char kind, List<NBTBase> all) {
        if (kind == 'B') {
            byte[] out = new byte[all.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = ((net.minecraft.nbt.NBTBase.NBTPrimitive) all.get(i)).getByte();
            }
            return new NBTTagByteArray(out);
        }
        if (kind == 'I') {
            int[] out = new int[all.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = ((net.minecraft.nbt.NBTBase.NBTPrimitive) all.get(i)).getInt();
            }
            return new NBTTagIntArray(out);
        }
        return list(all); // this game has no arrays of longs
    }

    /** A list, whose kinds must be one here: numbers of several become the first one's. */
    private static NBTTagList list(List<NBTBase> all) {
        NBTTagList out = new NBTTagList();
        all.forEach(out::appendTag);
        return out;
    }

    static NBTTagList list(double... values) {
        NBTTagList out = new NBTTagList();
        for (double v : values) {
            out.appendTag(new NBTTagDouble(v));
        }
        return out;
    }

    // --- JSON that keeps the types ---

    static NBTBase tag(JsonElement json) {
        List<NBTBase> all = new ArrayList<>();
        if (json.isJsonArray()) {
            json.getAsJsonArray().forEach(e -> all.add(tag(e)));
            return list(all);
        }
        if (json.isJsonPrimitive()) {
            return new NBTTagString(json.getAsString());
        }
        Map.Entry<String, JsonElement> entry = json.getAsJsonObject().entrySet().iterator().next();
        JsonElement v = entry.getValue();
        String kind = entry.getKey();
        if (kind.equals("C")) {
            NBTTagCompound c = new NBTTagCompound();
            v.getAsJsonObject().entrySet().forEach(e -> c.setTag(e.getKey(), tag(e.getValue())));
            return c;
        }
        if (kind.length() == 2) {
            v.getAsJsonArray().forEach(e -> all.add(new NBTTagLong(e.getAsLong())));
            return array(kind.charAt(0), all);
        }
        return switch (kind) {
            case "B" -> new NBTTagByte(v.getAsByte());
            case "S" -> new NBTTagShort(v.getAsShort());
            case "I" -> new NBTTagInt(v.getAsInt());
            case "L" -> new NBTTagLong(v.getAsLong());
            case "F" -> new NBTTagFloat(v.getAsFloat());
            case "D" -> new NBTTagDouble(v.getAsDouble());
            default -> throw new IllegalArgumentException("unknown tag " + kind);
        };
    }

    /** As a data file writes it, without the kinds of numbers. */
    static JsonElement plain(NBTBase tag) {
        if (tag instanceof NBTTagCompound c) {
            JsonObject out = new JsonObject();
            for (Object key : c.getKeySet()) {
                out.add((String) key, plain(c.getTag((String) key)));
            }
            return out;
        } else if (tag instanceof NBTTagList l) {
            JsonArray out = new JsonArray();
            l.tagList.forEach(e -> out.add(plain((NBTBase) e)));
            return out;
        }
        JsonElement told = json(tag);
        return told.isJsonObject() ? told.getAsJsonObject().entrySet().iterator().next().getValue() : told;
    }

    static JsonElement json(NBTBase tag) {
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        if (tag instanceof NBTTagString s) {
            return new JsonPrimitive(s.getString());
        } else if (tag instanceof NBTTagList l) {
            l.tagList.forEach(e -> a.add(json((NBTBase) e)));
            return a;
        } else if (tag instanceof NBTTagCompound c) {
            JsonObject fields = new JsonObject();
            for (Object key : c.getKeySet()) {
                fields.add((String) key, json(c.getTag((String) key)));
            }
            o.add("C", fields);
        } else if (tag instanceof NBTTagByte n) {
            o.addProperty("B", n.getByte());
        } else if (tag instanceof NBTTagShort n) {
            o.addProperty("S", n.getShort());
        } else if (tag instanceof NBTTagInt n) {
            o.addProperty("I", n.getInt());
        } else if (tag instanceof NBTTagLong n) {
            o.addProperty("L", n.getLong());
        } else if (tag instanceof NBTTagFloat n) {
            o.addProperty("F", n.getFloat());
        } else if (tag instanceof NBTTagDouble n) {
            o.addProperty("D", n.getDouble());
        } else if (tag instanceof NBTTagByteArray b) {
            for (byte x : b.getByteArray()) {
                a.add(x);
            }
            o.add("BA", a);
        } else {
            for (int x : ((NBTTagIntArray) tag).getIntArray()) {
                a.add(x);
            }
            o.add("IA", a);
        }
        return o;
    }

    static void check() {
        String text = "{\"a\":[1b,2b],\"b\":\"x\\\"y\\\\\",\"c\":[I;1,-2],\"d\":{},\"e\":1.5d,\"f\":3L}";
        if (!write(parse(text)).equals(text) || !write(tag(json(parse(text)))).equals(text)
                || !write(parse("{ x : 'q\"', \"mod:y\":true, z:[1.0f,2.5f] }")).equals("{\"mod:y\":1b,\"x\":\"q\\\"\",\"z\":[1.0f,2.5f]}")) {
            throw new AssertionError(write(parse(text)));
        }
    }
}
