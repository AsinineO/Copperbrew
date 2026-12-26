package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;

/**
 * The mods' key bindings. The export lists them, Horizon shows them in Controls and says each tick
 * which are held and how often each was pressed, and the mods read that from their own mappings.
 */
final class BridgeKeys {
    private BridgeKeys() {
    }

    /** Each key binding the mods add: its name, label, category, default key and modifiers. */
    static JsonArray describe(List<String> warnings) {
        JsonArray keys = new JsonArray();
        try {
            // Minecraft's own are the options' fields; NeoForge asks the mods for theirs as options are made.
            Options options = new Options(Minecraft.getInstance(), java.nio.file.Files.createTempDirectory("copperbrew").toFile());
            Set<String> vanilla = new HashSet<>();
            for (Field field : Options.class.getDeclaredFields()) {
                field.setAccessible(true);
                if (field.getType() == KeyMapping.class) {
                    vanilla.add(((KeyMapping) field.get(options)).getName());
                } else if (field.getType() == KeyMapping[].class && !field.getName().equals("keyMappings")) {
                    for (KeyMapping key : (KeyMapping[]) field.get(options)) {
                        vanilla.add(key.getName());
                    }
                }
            }
            for (KeyMapping key : all().values()) {
                if (vanilla.contains(key.getName())) {
                    continue;
                }
                JsonObject o = new JsonObject();
                o.addProperty("name", key.getName());
                o.addProperty("key", key.getDefaultKey().getName());
                o.addProperty("modifiers", modifiers(key));
                if (key.getCategory().label().getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents label) {
                    o.addProperty("category", label.getKey());
                }
                keys.add(o);
            }
        } catch (ReflectiveOperationException | java.io.IOException | RuntimeException | LinkageError e) {
            warnings.add("the mods' key bindings not read: " + e);
        }
        return keys;
    }

    /** The keyboard's keys held at the last update. */
    static Set<String> held = Set.of();

    /** What Horizon says of the keys: {@code {"down": [names], "clicks": {name: times}}}. */
    static void update(JsonObject keys) {
        try {
            // As the keyboard has it: some mods listen to the game being told of a key.
            Set<String> now = new HashSet<>();
            keys.getAsJsonArray("raw").forEach(name -> now.add(name.getAsString()));
            for (String key : held) {
                if (!now.contains(key)) {
                    press(com.mojang.blaze3d.platform.InputConstants.getKey(key), false);
                }
            }
            for (String key : now) {
                if (!held.contains(key)) {
                    press(com.mojang.blaze3d.platform.InputConstants.getKey(key), true);
                }
            }
            held = now;
            Set<String> down = new HashSet<>();
            keys.getAsJsonArray("down").forEach(name -> down.add(name.getAsString()));
            JsonObject clicks = keys.getAsJsonObject("clicks");
            for (KeyMapping key : all().values()) {
                key.setDown(down.contains(key.getName()));
                if (clicks.has(key.getName())) {
                    BridgeClient.set(KeyMapping.class, key, "clickCount", clicks.get(key.getName()).getAsInt());
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Tells the game of a key; what asks the keyboard itself (shift held in a menu) reads SDL's list, which no window of ours fills. */
    private static void press(com.mojang.blaze3d.platform.InputConstants.Key key, boolean down) {
        KeyMapping.set(key, down);
        if (key.getType() == com.mojang.blaze3d.platform.InputConstants.Type.KEYBOARD) {
            org.lwjgl.sdl.SDLKeyboard.SDL_GetKeyboardState().put(key.getValue(), (byte) (down ? 1 : 0));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, KeyMapping> all() throws ReflectiveOperationException {
        Field all = KeyMapping.class.getDeclaredField("ALL");
        all.setAccessible(true);
        return (Map<String, KeyMapping>) all.get(null);
    }

    /** NeoForge's default modifier for a key, in the numbers Horizon uses (shift 1, control 2, alt 4). */
    private static int modifiers(KeyMapping key) {
        try {
            return switch (KeyMapping.class.getMethod("getDefaultKeyModifier").invoke(key).toString()) {
                case "SHIFT" -> 1;
                case "CONTROL" -> 2;
                case "ALT" -> 4;
                default -> 0;
            };
        } catch (ReflectiveOperationException notNeoForge) {
            return 0;
        }
    }
}
