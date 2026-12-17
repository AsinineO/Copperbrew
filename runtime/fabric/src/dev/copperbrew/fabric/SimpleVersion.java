package dev.copperbrew.fabric;

import java.util.ArrayList;
import java.util.List;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;

/**
 * A version compared by its dot-separated numeric parts, then by its pre-release part, as Fabric
 * compares semantic versions; anything after {@code +} is build metadata and ignored. Also reads
 * Fabric's version ranges: {@code *}, {@code =}, {@code >=}, {@code >}, {@code <=}, {@code <},
 * {@code ~} (same minor), {@code ^} (same major), a trailing {@code -} (any pre-release), several
 * conditions separated by spaces (all must hold) and {@code ||} (either).
 */
public final class SimpleVersion implements Version {
    private final String text;
    private final long[] parts;
    private final String pre;

    private SimpleVersion(String text, long[] parts, String pre) {
        this.text = text;
        this.parts = parts;
        this.pre = pre;
    }

    public static SimpleVersion parse(String text) throws VersionParsingException {
        if (text == null || text.isBlank()) {
            throw new VersionParsingException("empty version");
        }
        String core = text.strip();
        int plus = core.indexOf('+');
        if (plus >= 0) {
            core = core.substring(0, plus);
        }
        String pre = null;
        int dash = core.indexOf('-');
        if (dash >= 0) {
            pre = core.substring(dash + 1);
            core = core.substring(0, dash);
        }
        String[] pieces = core.split("\\.");
        List<Long> numbers = new ArrayList<>();
        for (String piece : pieces) {
            try {
                numbers.add(Long.parseLong(piece));
            } catch (NumberFormatException e) {
                // A non-numeric version (Fabric allows them) compares as text.
                return new SimpleVersion(text, new long[0], text);
            }
        }
        long[] parts = new long[numbers.size()];
        for (int i = 0; i < parts.length; i++) {
            parts[i] = numbers.get(i);
        }
        return new SimpleVersion(text, parts, pre);
    }

    /** A version that cannot fail to parse, for metadata. */
    static SimpleVersion lenient(String text) {
        try {
            return parse(text == null ? "0" : text);
        } catch (VersionParsingException e) {
            return new SimpleVersion(String.valueOf(text), new long[0], String.valueOf(text));
        }
    }

    @Override
    public String getFriendlyString() {
        return text;
    }

    @Override
    public String toString() {
        return text;
    }

    @Override
    public int compareTo(Version other) {
        SimpleVersion o = other instanceof SimpleVersion s ? s : lenient(other.getFriendlyString());
        for (int i = 0; i < Math.max(parts.length, o.parts.length); i++) {
            long a = i < parts.length ? parts[i] : 0;
            long b = i < o.parts.length ? o.parts[i] : 0;
            if (a != b) {
                return Long.compare(a, b);
            }
        }
        if (pre == null || o.pre == null) {
            // A release sorts after its pre-releases.
            return pre == null ? (o.pre == null ? 0 : 1) : -1;
        }
        return pre.compareTo(o.pre);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Version v && compareTo(v) == 0;
    }

    @Override
    public int hashCode() {
        return text.hashCode();
    }

    public static VersionPredicate predicate(String text) throws VersionParsingException {
        String s = text == null ? "*" : text.strip();
        if (s.contains("||")) {
            List<VersionPredicate> any = new ArrayList<>();
            for (String part : s.split("\\|\\|")) {
                any.add(predicate(part));
            }
            return v -> any.stream().anyMatch(p -> p.test(v));
        }
        String[] conditions = s.split("\\s+");
        if (conditions.length > 1) {
            List<VersionPredicate> all = new ArrayList<>();
            for (String part : conditions) {
                all.add(predicate(part));
            }
            return v -> all.stream().allMatch(p -> p.test(v));
        }
        if (s.isEmpty() || s.equals("*")) {
            return v -> true;
        }
        String op = "=";
        for (String candidate : new String[] {">=", "<=", ">", "<", "=", "~", "^"}) {
            if (s.startsWith(candidate)) {
                op = candidate;
                s = s.substring(candidate.length());
                break;
            }
        }
        // A trailing "-" (as in "~26.3-") allows pre-releases; this front end always does.
        if (s.endsWith("-")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.endsWith(".x") || s.endsWith(".*")) {
            op = op.equals("=") ? "^x" + (s.length() - s.replace(".", "").length()) : op;
            s = s.substring(0, s.length() - 2);
        }
        SimpleVersion bound = parse(s);
        String o = op;
        return v -> {
            int c = v.compareTo(bound);
            SimpleVersion sv = v instanceof SimpleVersion x ? x : lenient(v.getFriendlyString());
            switch (o) {
                case ">=":
                    return c >= 0;
                case "<=":
                    return c <= 0;
                case ">":
                    return c > 0;
                case "<":
                    return c < 0;
                case "~":
                    return c >= 0 && samePrefix(sv, bound, 2);
                case "^":
                    return c >= 0 && samePrefix(sv, bound, 1);
                default:
                    if (o.startsWith("^x")) {
                        return samePrefix(sv, bound, Integer.parseInt(o.substring(2)));
                    }
                    return c == 0;
            }
        };
    }

    private static boolean samePrefix(SimpleVersion a, SimpleVersion b, int n) {
        for (int i = 0; i < n && i < b.parts.length; i++) {
            long x = i < a.parts.length ? a.parts[i] : 0;
            if (x != b.parts[i]) {
                return false;
            }
        }
        return true;
    }
}
