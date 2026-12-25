package dev.copperbrew.translate;

import java.util.HashMap;
import java.util.Map;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Copperbrew's stand-ins for what the new game no longer has (compat/), found by name and types:
 * a public static method named as the lost method, taking its object first; {@code Owner_static_name}
 * for a static one, {@code new_Owner} for a constructor, {@code get_name}/{@code set_name} for a
 * field and {@code get_Owner_static_name} for a static field.
 */
final class Shims {
    /** Name and parameter types to the class and the whole method. */
    private final Map<String, String[]> methods = new HashMap<>();
    private final Index now;

    Shims(Index shims, Index now) {
        this.now = now;
        for (Index.Shape s : shims.all()) {
            s.methods().forEach((m, access) -> {
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_PUBLIC)) == (Opcodes.ACC_STATIC | Opcodes.ACC_PUBLIC)) {
                    int at = m.indexOf('(');
                    methods.put(m.substring(0, m.indexOf(')') + 1), new String[] {s.name(), m.substring(0, at), m.substring(at)});
                }
            });
        }
    }

    /** {class, name, descriptor} of the stand-in, or null. */
    String[] instance(String name, String owner, String desc) {
        for (String c : now.lineage(owner)) {
            String[] found = methods.get(name + "(L" + c + ";" + desc.substring(1, desc.indexOf(')') + 1));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    String[] fixed(String name, String desc) {
        return methods.get(name + desc.substring(0, desc.indexOf(')') + 1));
    }

    /** A static method, which a class shares with those that extend it. */
    String[] inherited(String prefix, String owner, String name, String desc) {
        for (String c : now.lineage(owner)) {
            String[] found = fixed(prefix + simple(c) + "_static_" + name, desc);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    static String simple(String owner) {
        return owner.substring(Math.max(owner.lastIndexOf('/'), owner.lastIndexOf('$')) + 1);
    }

    static Type returned(String[] shim) {
        return Type.getReturnType(shim[2]);
    }
}
