package dev.copperbrew.fabric.game;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Minecraft's private members by their real names, in a game whose loader numbers them
 * ({@code m_123_}, {@code field_123}): {@code names.tsrg}, which build.py packs beside this class.
 */
public final class Names {
    /** For each class, its fields by name and its methods by name and parameters. */
    private static final Map<String, Map<String, String>> NUMBERS = read();

    /** A numbered member's name; the numbers are the same in every class that has the member. */
    private static final Map<String, String> NAMES = new HashMap<>();

    static {
        for (var inside : NUMBERS.values()) {
            inside.forEach((name, number) -> NAMES.put(number, name.replaceFirst("\\(.*", "")));
        }
    }

    private Names() {
    }

    private static Map<String, Map<String, String>> read() {
        Map<String, Map<String, String>> all = new HashMap<>();
        try (var in = new BufferedReader(new InputStreamReader(Names.class.getResourceAsStream("/names.tsrg"), StandardCharsets.UTF_8))) {
            Map<String, String> inside = null;
            for (String line; (line = in.readLine()) != null;) {
                String[] parts = line.strip().split(" ");
                if (!line.startsWith("\t")) {
                    all.put(parts[0].replace('/', '.'), inside = new HashMap<>());
                } else if (parts.length == 2) {
                    inside.put(parts[0], parts[1]);
                } else {
                    inside.put(parts[0] + parts[1].substring(0, parts[1].indexOf(')') + 1), parts[2]);
                }
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return all;
    }

    private static String number(Class<?> owner, String member, String name) {
        return NUMBERS.getOrDefault(owner.getName(), Map.of()).getOrDefault(member, name);
    }

    public static String of(java.lang.reflect.Member member) {
        return NAMES.getOrDefault(member.getName(), member.getName());
    }

    public static String field(Class<?> owner, String name) {
        return number(owner, name, name);
    }

    public static Field declaredField(Class<?> owner, String name) throws NoSuchFieldException {
        return owner.getDeclaredField(field(owner, name));
    }

    public static Method declaredMethod(Class<?> owner, String name, Class<?>... takes) throws NoSuchMethodException {
        String text = MethodType.methodType(void.class, takes).toMethodDescriptorString();
        return owner.getDeclaredMethod(number(owner, name + text.substring(0, text.indexOf(')') + 1), name), takes);
    }
}
