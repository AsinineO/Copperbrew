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
    private static final java.util.regex.Pattern CLASS = java.util.regex.Pattern.compile("L([^;]+);");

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
            java.util.List<String> lines = in.lines().collect(java.util.stream.Collectors.toList());
            // Before 1.17 the running classes have names of the loader's own, too.
            Map<String, String> classes = new HashMap<>();
            for (String line : lines) {
                String[] parts = line.strip().split(" ");
                if (!line.startsWith("\t") && !parts[0].equals(parts[1])) {
                    classes.put(parts[0], parts[1]);
                }
            }
            for (String line : lines) {
                String[] parts = line.strip().split(" ");
                if (!line.startsWith("\t")) {
                    all.put(parts[1].replace('/', '.'), inside = new HashMap<>());
                } else if (parts.length == 2) {
                    inside.put(parts[0], parts[1]);
                } else {
                    String takes = parts[1].substring(0, parts[1].indexOf(')') + 1);
                    inside.put(parts[0] + (classes.isEmpty() ? takes : CLASS.matcher(takes).replaceAll(m ->
                            java.util.regex.Matcher.quoteReplacement("L" + classes.getOrDefault(m.group(1), m.group(1)) + ";"))), parts[2]);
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
