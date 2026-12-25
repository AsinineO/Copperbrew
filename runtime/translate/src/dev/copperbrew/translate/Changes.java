package dev.copperbrew.translate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.commons.SimpleRemapper;

/**
 * What became of an older game's classes and members in the new one, found by comparing the two:
 * a class that moved keeps its name or most of its members; a method that was renamed keeps its
 * parameters and return type.
 */
final class Changes {
    final Index old;
    final Index now;
    final Map<String, String> classes = new HashMap<>();
    final Remapper remapper;
    /** Old classes that come along, by their new name. */
    final Map<String, String> carried = new HashMap<>();
    static final String GONE = "copperbrew/gone/";

    Changes(Index old, Index now, Map<String, String> known) {
        this.old = old;
        this.now = now;
        classes.putAll(known);
        Map<String, List<Index.Shape>> added = new HashMap<>();
        for (Index.Shape s : now.all()) {
            if (old.get(s.name()) == null && Translator.games(s.name())) {
                added.computeIfAbsent(simple(s.name()), k -> new ArrayList<>()).add(s);
            }
        }
        List<Index.Shape> gone = new ArrayList<>();
        for (Index.Shape s : List.copyOf(old.all())) {
            if (Translator.games(s.name()) && now.get(s.name()) == null && !classes.containsKey(s.name())) {
                List<Index.Shape> same = added.getOrDefault(simple(s.name()), List.of());
                Index.Shape best = best(s, same);
                if (best != null) {
                    classes.put(s.name(), best.name());
                } else {
                    gone.add(s);
                }
            }
        }
        // No class of that name: one with most of the same members, in the same package or not.
        List<Index.Shape> rest = new ArrayList<>();
        Set<String> taken = new HashSet<>(classes.values());
        added.values().forEach(l -> l.stream().filter(s -> !taken.contains(s.name())).forEach(rest::add));
        for (Index.Shape s : gone) {
            int members = s.methods().size() + s.fields().size();
            Index.Shape best = members < 4 ? null : best(s, rest);
            if (best != null && likeness(s, best) >= (alike(simple(s.name()), simple(best.name())) > 0.5 ? 0.6 : 0.85)) {
                classes.put(s.name(), best.name());
            }
        }
        // The inner classes of a class that was renamed.
        for (Index.Shape s : gone) {
            int inner = s.name().lastIndexOf('$');
            String outer = inner < 0 ? null : classes.get(s.name().substring(0, inner));
            if (outer != null && now.get(outer + s.name().substring(inner)) != null) {
                classes.putIfAbsent(s.name(), outer + s.name().substring(inner));
            }
        }
        // What is left has no successor: the old class comes along, beside the game.
        for (Index.Shape s : gone) {
            if (classes.putIfAbsent(s.name(), GONE + s.name()) == null) {
                carried.put(GONE + s.name(), s.name());
            }
        }
        remapper = new SimpleRemapper(Opcodes.ASM9, classes);
    }

    private static String simple(String name) {
        return name.substring(name.lastIndexOf('/') + 1);
    }

    private static Index.Shape best(Index.Shape s, List<Index.Shape> among) {
        Index.Shape best = null;
        double most = -1;
        for (Index.Shape c : among) {
            double like = likeness(s, c);
            if (like > most) {
                most = like;
                best = c;
            }
        }
        return best;
    }

    /** How many members two classes share by name, 0 to 1. */
    static double likeness(Index.Shape a, Index.Shape b) {
        Set<String> x = names(a);
        Set<String> y = names(b);
        if (x.isEmpty() || y.isEmpty()) {
            return 0;
        }
        Set<String> both = new HashSet<>(x);
        both.retainAll(y);
        return 2.0 * both.size() / (x.size() + y.size());
    }

    private static Set<String> names(Index.Shape s) {
        Set<String> names = new HashSet<>(s.fields().keySet());
        for (String m : s.methods().keySet()) {
            String name = m.substring(0, m.indexOf('('));
            if (!name.startsWith("<") && !name.startsWith("lambda$")) {
                names.add(name + "()");
            }
        }
        return names;
    }

    /**
     * What a method the new game lacks is called now: one of the same class (or above it) with the
     * same parameters and return, new since the old game, and with a name alike. {@code desc} is in new names.
     */
    String renamed(String oldOwner, String owner, String name, String desc) {
        String best = null;
        double most = 0.73;
        for (String c : now.lineage(owner)) {
            Index.Shape shape = now.get(c);
            if (shape == null || c.startsWith("java/")) {
                continue;
            }
            for (String m : shape.methods().keySet()) {
                int at = m.indexOf('(');
                String candidate = m.substring(0, at);
                if (candidate.startsWith("<") || candidate.contains("$") || !m.substring(at).equals(desc)
                        || oldHas(oldOwner, candidate)) {
                    continue;
                }
                double like = alike(bare(name), bare(candidate));
                if (like > most) {
                    most = like;
                    best = candidate;
                }
            }
        }
        return best;
    }

    /** The old class already had a method of that name: it is another one, not the new name of this. */
    private boolean oldHas(String owner, String name) {
        for (String c : old.lineage(owner)) {
            Index.Shape shape = old.get(c);
            if (shape != null && shape.methods().keySet().stream().anyMatch(m -> m.startsWith(name + "("))) {
                return true;
            }
        }
        return false;
    }

    /** "getIcon" and "icon" are the same name. */
    private static String bare(String name) {
        for (String prefix : new String[] {"get", "is"}) {
            if (name.length() > prefix.length() && name.startsWith(prefix) && Character.isUpperCase(name.charAt(prefix.length()))) {
                name = name.substring(prefix.length());
            }
        }
        return name.toLowerCase(java.util.Locale.ROOT);
    }

    /** 1 for the same name, 0 for nothing in common: by the longest run of letters in order. */
    static double alike(String a, String b) {
        int[][] run = new int[a.length() + 1][b.length() + 1];
        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                run[i][j] = a.charAt(i - 1) == b.charAt(j - 1) ? run[i - 1][j - 1] + 1 : Math.max(run[i - 1][j], run[i][j - 1]);
            }
        }
        return 2.0 * run[a.length()][b.length()] / (a.length() + b.length());
    }

    /**
     * A method of the same name whose parameters accept what the caller has and whose return the
     * caller can use (perhaps after a cast), as name and descriptor; null if there is none.
     */
    String accepting(String owner, String name, String desc) {
        Type[] args = Type.getArgumentTypes(desc);
        Type wanted = Type.getReturnType(desc);
        for (String c : now.lineage(owner)) {
            Index.Shape shape = now.get(c);
            if (shape == null) {
                continue;
            }
            for (String m : shape.methods().keySet()) {
                if (!m.startsWith(name + "(")) {
                    continue;
                }
                String d = m.substring(name.length());
                Type[] takes = Type.getArgumentTypes(d);
                boolean fits = takes.length == args.length && returns(Type.getReturnType(d), wanted);
                for (int i = 0; fits && i < args.length; i++) {
                    fits = takes[i].equals(args[i]) || takes[i].getSort() == Type.OBJECT && args[i].getSort() == Type.OBJECT
                            && now.isA(args[i].getInternalName(), takes[i].getInternalName());
                }
                if (fits) {
                    return m;
                }
            }
        }
        return null;
    }

    /** Whether a value of one type can stand where the other is wanted, a cast allowed. */
    boolean related(Type a, Type b) {
        return a.equals(b) || a.getSort() == Type.OBJECT && b.getSort() == Type.OBJECT
                && (now.isA(a.getInternalName(), b.getInternalName()) || now.isA(b.getInternalName(), a.getInternalName()));
    }

    /** For each of {@code wanted}, the place in {@code given} (in order) it comes from, or -1 where none fits. */
    int[] match(Type[] given, Type[] wanted) {
        int[] from = new int[wanted.length];
        int next = 0;
        for (int i = 0; i < wanted.length; i++) {
            from[i] = next < given.length && related(given[next], wanted[i]) ? next++ : -1;
        }
        return next == given.length ? from : null;
    }

    /** Methods of that name in the class and above it: the class and the method, nearest first. */
    List<String[]> named(String owner, String name) {
        List<String[]> found = new ArrayList<>();
        for (String c : now.lineage(owner)) {
            Index.Shape shape = now.get(c);
            if (shape != null) {
                shape.methods().keySet().stream().filter(m -> m.startsWith(name + "(")).sorted()
                        .forEach(m -> found.add(new String[] {c, m.substring(name.length())}));
            }
        }
        return found;
    }

    boolean returns(Type gives, Type wanted) {
        if (gives.equals(wanted) || wanted.getSort() == Type.VOID) {
            return true;
        }
        return gives.getSort() == Type.OBJECT && wanted.getSort() == Type.OBJECT
                && (now.isA(gives.getInternalName(), wanted.getInternalName()) || now.isA(wanted.getInternalName(), gives.getInternalName()));
    }
}
