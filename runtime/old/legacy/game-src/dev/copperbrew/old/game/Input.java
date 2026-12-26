package dev.copperbrew.old.game;

import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

/** The mouse and the keys, put where LWJGL 2's games read them. */
final class Input {
    private Input() {
    }

    /** A key of this game by Horizon's name for it. */
    static String name(int code) {
        if (code < 0) {
            return "key.mouse." + new String[] {"left", "right", "middle"}[Math.min(2, code + 100)];
        }
        for (var known : KEYS.entrySet()) {
            if (known.getValue() == code) {
                return "key.keyboard." + known.getKey();
            }
        }
        return code == 0 ? "key.keyboard.unknown" : "key.keyboard." + Keyboard.getKeyName(code).toLowerCase(java.util.Locale.ROOT);
    }

    private static double number(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsDouble() : 0;
    }

    /** The key pressed whose letter is still to come: this game hears both at once. */
    private static int letter;

    static void put(Minecraft minecraft, GuiScreen screen, JsonObject request) throws ReflectiveOperationException, java.io.IOException {
        String kind = request.get("input").getAsString();
        int mods = (int) number(request, "mods");
        ByteBuffer down = (ByteBuffer) field(Keyboard.class, "keyDownBuffer").get(null);
        down.put(Keyboard.KEY_LSHIFT, (byte) ((mods & 3) != 0 ? 1 : 0));
        down.put(Keyboard.KEY_LCONTROL, (byte) ((mods & 192) != 0 ? 1 : 0));
        down.put(Keyboard.KEY_LMENU, (byte) ((mods & 768) != 0 ? 1 : 0));
        int button = (int) number(request, "button"); // 26.3 counts left 1, middle 2, right 3; here left 0, right 1, middle 2
        button = button == 3 ? 1 : button == 2 ? 2 : button - 1;
        switch (kind) {
            case "press":
                mouse(minecraft, screen, request, button, true, 0);
                break;
            case "release":
                mouse(minecraft, screen, request, button, false, 0);
                break;
            case "drag":
            case "move":
                mouse(minecraft, screen, request, -1, false, 0);
                break;
            case "scroll":
                mouse(minecraft, screen, request, -1, false, (int) Math.round(number(request, "dy") * 120));
                break;
            case "key": {
                int key = key(request.get("name").getAsString());
                String name = Keyboard.getKeyName(key);
                boolean writes = (mods & (192 | 768)) == 0 && request.get("name").getAsString().matches("key\\.keyboard\\.(.|space|comma|period|slash|semicolon|apostrophe|minus|equal|backslash|grave\\.accent|left\\.bracket|right\\.bracket|keypad\\.(\\d|decimal|add|subtract|multiply|divide))");
                down.put(key, (byte) 1);
                letter = key;
                if (!writes) {
                    char typed = key == Keyboard.KEY_ESCAPE ? 27 : key == Keyboard.KEY_BACK ? 8 : key == Keyboard.KEY_RETURN || key == Keyboard.KEY_NUMPADENTER ? 13
                            : key == Keyboard.KEY_TAB ? 9 : (mods & 192) != 0 && name != null && name.length() == 1 ? (char) (name.charAt(0) & 31) : 0;
                    keyboard(minecraft, screen, key, typed, true);
                }
                break;
            }
            case "char":
                keyboard(minecraft, screen, letter, (char) number(request, "codepoint"), true);
                letter = 0;
                break;
            case "key_release": {
                int key = key(request.get("name").getAsString());
                down.put(key, (byte) 0);
                keyboard(minecraft, screen, key, (char) 0, false);
                break;
            }
            case "close":
                Pictures.close(minecraft);
                break;
            default:
        }
    }

    /** The keyboard's own keys held now, for mods that ask it and not the game. */
    static void held(com.google.gson.JsonArray names) {
        try {
            ByteBuffer down = (ByteBuffer) field(Keyboard.class, "keyDownBuffer").get(null);
            for (int i = 0; i < down.capacity(); i++) {
                down.put(i, (byte) 0);
            }
            for (com.google.gson.JsonElement name : names) {
                down.put(key(name.getAsString()), (byte) 1);
            }
        } catch (ReflectiveOperationException e) {
            Bridge.problem(e);
        }
    }

    private static Field field(Class<?> of, String name) throws ReflectiveOperationException {
        Field f = of.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static void mouse(Minecraft minecraft, GuiScreen screen, JsonObject request, int button, boolean pressed, int wheel) throws ReflectiveOperationException, java.io.IOException {
        int x = (int) number(request, "x");
        int y = minecraft.displayHeight - 1 - (int) number(request, "y");
        for (String at : new String[] {"x", "event_x"}) {
            field(Mouse.class, at).setInt(null, x);
        }
        for (String at : new String[] {"y", "event_y"}) {
            field(Mouse.class, at).setInt(null, y);
        }
        field(Mouse.class, "eventButton").setInt(null, button);
        field(Mouse.class, "eventState").setBoolean(null, pressed);
        field(Mouse.class, "event_dwheel").setInt(null, wheel);
        field(Mouse.class, "event_nanos").setLong(null, System.nanoTime());
        ByteBuffer buttons = (ByteBuffer) field(Mouse.class, "buttons").get(null);
        if (button >= 0 && button < buttons.capacity()) {
            buttons.put(button, (byte) (pressed ? 1 : 0));
        }
        Pictures.heard(screen, true);
    }

    private static void keyboard(Minecraft minecraft, GuiScreen screen, int key, char typed, boolean pressed) throws ReflectiveOperationException, java.io.IOException {
        Object event = field(Keyboard.class, "current_event").get(null);
        field(event.getClass(), "key").setInt(event, key);
        field(event.getClass(), "character").setInt(event, typed);
        field(event.getClass(), "state").setBoolean(event, pressed);
        field(event.getClass(), "repeat").setBoolean(event, false);
        Pictures.heard(screen, false);
    }

    private static final Map<String, Integer> KEYS = new HashMap<>();

    static {
        Object[][] named = {{"escape", Keyboard.KEY_ESCAPE}, {"enter", Keyboard.KEY_RETURN}, {"backspace", Keyboard.KEY_BACK}, {"left.shift", Keyboard.KEY_LSHIFT},
            {"right.shift", Keyboard.KEY_RSHIFT}, {"left.control", Keyboard.KEY_LCONTROL}, {"right.control", Keyboard.KEY_RCONTROL}, {"left.alt", Keyboard.KEY_LMENU},
            {"right.alt", Keyboard.KEY_RMENU}, {"page.up", Keyboard.KEY_PRIOR}, {"page.down", Keyboard.KEY_NEXT}, {"equal", Keyboard.KEY_EQUALS},
            {"left.bracket", Keyboard.KEY_LBRACKET}, {"right.bracket", Keyboard.KEY_RBRACKET}, {"delete", Keyboard.KEY_DELETE}, {"grave.accent", Keyboard.KEY_GRAVE}, {"caps.lock", Keyboard.KEY_CAPITAL},
            {"keypad.enter", Keyboard.KEY_NUMPADENTER}, {"keypad.add", Keyboard.KEY_ADD}, {"keypad.subtract", Keyboard.KEY_SUBTRACT},
            {"keypad.multiply", Keyboard.KEY_MULTIPLY}, {"keypad.divide", Keyboard.KEY_DIVIDE}, {"keypad.decimal", Keyboard.KEY_DECIMAL}};
        for (Object[] one : named) {
            KEYS.put((String) one[0], (Integer) one[1]);
        }
        for (int i = 0; i < 10; i++) {
            KEYS.put("keypad." + i, Keyboard.getKeyIndex("NUMPAD" + i));
        }
    }

    /** A key as Horizon names it, by this game's number. */
    static int key(String name) {
        String plain = name.startsWith("key.keyboard.") ? name.substring("key.keyboard.".length()) : name;
        Integer known = KEYS.get(plain);
        return known != null ? known : Keyboard.getKeyIndex(plain.toUpperCase(java.util.Locale.ROOT));
    }
}
