package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.util.FormattedCharSequence;

/**
 * Texts as Horizon builds them: {@code {"text"}} or {@code {"translate","with"}}, then
 * {@code "extra"}, each with its style ({@code color} as {@code #RRGGBB}, {@code bold},
 * {@code italic}, {@code underlined}, {@code strikethrough}, {@code obfuscated}).
 */
final class BridgeText {
    private BridgeText() {
    }

    /**
     * A component as it stands, translations left for Horizon to make with the mods' language
     * files: what a mod says to a player in chat.
     */
    static JsonObject of(Component c) {
        JsonObject o = new JsonObject();
        if (c.getContents() instanceof TranslatableContents t) {
            o.addProperty("translate", t.getKey());
            JsonArray with = new JsonArray();
            for (Object arg : t.getArgs()) {
                with.add(arg instanceof Component a ? of(a) : literal(String.valueOf(arg), Style.EMPTY));
            }
            o.add("with", with);
        } else {
            StringBuilder own = new StringBuilder();
            c.getContents().visit(part -> {
                own.append(part);
                return java.util.Optional.empty();
            });
            o.addProperty("text", own.toString());
        }
        style(o, c.getStyle());
        if (!c.getSiblings().isEmpty()) {
            JsonArray extra = new JsonArray();
            c.getSiblings().forEach(s -> extra.add(of(s)));
            o.add("extra", extra);
        }
        return o;
    }

    /**
     * Text laid out for drawing (already translated, in visual order): one literal run for each
     * stretch of one style, so what Horizon draws is what the screen measured.
     */
    static JsonObject of(FormattedCharSequence text) {
        JsonArray runs = new JsonArray();
        StringBuilder run = new StringBuilder();
        Style[] runStyle = {null};
        text.accept((index, style, codepoint) -> {
            if (runStyle[0] != null && !runStyle[0].equals(style)) {
                runs.add(literal(run.toString(), runStyle[0]));
                run.setLength(0);
            }
            runStyle[0] = style;
            run.appendCodePoint(codepoint);
            return true;
        });
        if (runStyle[0] != null && run.length() > 0) {
            runs.add(literal(run.toString(), runStyle[0]));
        }
        if (runs.size() == 1) {
            return runs.get(0).getAsJsonObject();
        }
        JsonObject o = new JsonObject();
        o.addProperty("text", "");
        o.add("extra", runs);
        return o;
    }

    static JsonObject literal(String text, Style style) {
        JsonObject o = new JsonObject();
        o.addProperty("text", text);
        style(o, style);
        return o;
    }

    private static void style(JsonObject o, Style style) {
        TextColor color = style.getColor();
        if (color != null) {
            o.addProperty("color", String.format("#%06X", color.getValue() & 0xFFFFFF));
        }
        if (style.isBold()) {
            o.addProperty("bold", true);
        }
        if (style.isItalic()) {
            o.addProperty("italic", true);
        }
        if (style.isUnderlined()) {
            o.addProperty("underlined", true);
        }
        if (style.isStrikethrough()) {
            o.addProperty("strikethrough", true);
        }
        if (style.isObfuscated()) {
            o.addProperty("obfuscated", true);
        }
    }
}
