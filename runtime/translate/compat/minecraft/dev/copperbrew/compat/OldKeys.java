package dev.copperbrew.compat;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.HashMap;
import java.util.Map;

/**
 * Minecraft 26.3 numbers keys, mouse buttons and modifiers as SDL does, those before as GLFW did, and
 * the numbers are in the mods' own code. The translator puts these around the game's methods that
 * take or give such numbers: the mod goes on with GLFW's.
 */
public final class OldKeys {
    private OldKeys() {
    }

    /** Each key both have: GLFW's number, SDL's. */
    private static final int[] KEYS = {
        32, 44, 39, 52, 44, 54, 45, 45, 46, 55, 47, 56, 48, 39, 49, 30, 50, 31, 51, 32, 52, 33, 53, 34, 54,
        35, 55, 36, 56, 37, 57, 38, 59, 51, 61, 46, 65, 4, 66, 5, 67, 6, 68, 7, 69, 8, 70, 9, 71, 10, 72, 11,
        73, 12, 74, 13, 75, 14, 76, 15, 77, 16, 78, 17, 79, 18, 80, 19, 81, 20, 82, 21, 83, 22, 84, 23, 85,
        24, 86, 25, 87, 26, 88, 27, 89, 28, 90, 29, 91, 47, 92, 49, 93, 48, 96, 53, 161, 100, 162, 50, 256,
        41, 257, 40, 258, 43, 259, 42, 260, 73, 261, 76, 262, 79, 263, 80, 264, 81, 265, 82, 266, 75, 267, 78,
        268, 74, 269, 77, 280, 57, 281, 71, 282, 83, 283, 70, 284, 72, 290, 58, 291, 59, 292, 60, 293, 61,
        294, 62, 295, 63, 296, 64, 297, 65, 298, 66, 299, 67, 300, 68, 301, 69, 302, 104, 303, 105, 304, 106,
        305, 107, 306, 108, 307, 109, 308, 110, 309, 111, 310, 112, 311, 113, 312, 114, 313, 115, 320, 98,
        321, 89, 322, 90, 323, 91, 324, 92, 325, 93, 326, 94, 327, 95, 328, 96, 329, 97, 330, 220, 331, 84,
        332, 85, 333, 86, 334, 87, 335, 88, 336, 103, 340, 225, 341, 224, 342, 226, 343, 227, 344, 229, 345,
        228, 346, 230, 347, 231, 348, 118
    };
    /** GLFW's keys start at 32, so its mouse buttons tell themselves apart. */
    private static final int FIRST_KEY = 32;
    private static final Map<Integer, Integer> NOW = new HashMap<>();
    private static final Map<Integer, Integer> BEFORE = new HashMap<>();

    static {
        for (int i = 0; i < KEYS.length; i += 2) {
            NOW.put(KEYS[i], KEYS[i + 1]);
            BEFORE.put(KEYS[i + 1], KEYS[i]);
        }
    }

    /** A key or mouse button, from the mod to the game. */
    public static int now(int old) {
        return old < 0 ? 0 : old >= FIRST_KEY ? NOW.getOrDefault(old, 0) : button(old, 1);
    }

    /** A key, from the game to the mod. */
    public static int key(int now) {
        return BEFORE.getOrDefault(now, -1);
    }

    /** A mouse button, from the game to the mod. */
    public static int mouse(int now) {
        return button(now - 1, 0);
    }

    /** SDL has the middle button second, GLFW the right one. */
    private static int button(int fromZero, int first) {
        return first + (fromZero == 1 ? 2 : fromZero == 2 ? 1 : fromZero);
    }

    public static int value(InputConstants.Key key) {
        return key.getType() == InputConstants.Type.MOUSE ? mouse(key.getValue()) : key(key.getValue());
    }

    /** Shift, control, alt, super, caps lock and num lock: GLFW's bit, SDL's bits. */
    private static final int[] MODIFIERS = {1, InputConstants.MOD_SHIFT, 2, InputConstants.MOD_CONTROL, 4, InputConstants.MOD_ALT,
        8, InputConstants.MOD_SUPER, 16, InputConstants.MOD_CAPS_LOCK, 32, InputConstants.MOD_NUM_LOCK};

    public static int modifiersNow(int old) {
        return modifiers(old, 0);
    }

    public static int modifiers(int now) {
        return modifiers(now, 1);
    }

    private static int modifiers(int given, int from) {
        int made = 0;
        for (int i = 0; i < MODIFIERS.length; i += 2) {
            made |= (given & MODIFIERS[i + from]) != 0 ? MODIFIERS[i + 1 - from] : 0;
        }
        return made;
    }
}
