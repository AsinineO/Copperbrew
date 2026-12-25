package dev.copperbrew.translate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * A mod's patches to the game's classes (its mixins), made to fit what those classes look like now:
 * a hook on a method that takes other parameters is given those and passes on the ones the mod
 * knows, and what a patch borrows from its class ({@code @Shadow}, {@code @Accessor}) and is not
 * there any more goes the way every other lost field and method goes ({@link Translator}).
 */
final class Mixins {
    private static final String MIXIN = "Lorg/spongepowered/asm/mixin/";
    private static final String EXTRAS = "Lcom/llamalad7/mixinextras/injector/";
    private static final String CALLBACK = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";

    private static final int PRIVATE_STATIC = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC;

    private final Translator translator;
    private final Changes changes;
    private final Index now;

    Mixins(Translator translator, Changes changes) {
        this.translator = translator;
        this.changes = changes;
        this.now = changes.now;
    }

    boolean repair(ClassNode node) {
        List<String> targets = targets(node);
        // shortcut: a patch for several classes at once stays as it is, until a mod's needs it
        if (targets.size() != 1 || now.get(targets.get(0)) == null) {
            return false;
        }
        String target = targets.get(0);
        Index.Shape shape = now.get(target);
        boolean changed = borrowed(node, shape) | accessors(node, shape);
        for (MethodNode method : List.copyOf(node.methods)) {
            for (AnnotationNode a : annotations(method.visibleAnnotations, method.invisibleAnnotations)) {
                if (value(a, "method") instanceof List<?> selectors && selectors.size() == 1 && selectors.get(0) instanceof String selector) {
                    boolean inject = a.desc.equals(MIXIN + "injection/Inject;");
                    String found = found(shape, selector);
                    if (found == null && inject && selector.indexOf('(') < 0) {
                        // Several of that name: the one the hook's own parameters are for, if any.
                        Type[] takes = taken(method);
                        List<String> named = shape.methods().keySet().stream().filter(m -> m.startsWith(name(selector) + "(")).toList();
                        if (takes != null && takes.length > 0 && !named.isEmpty()) {
                            found = named.stream().filter(m -> sources(Type.getArgumentTypes(m.substring(m.indexOf('('))), takes) != null)
                                    .min(shortest()).orElse(null);
                            if (found == null) {
                                translator.lost("hook " + method.name + " on " + target + "." + selector);
                                node.methods.remove(method);
                                changed = true;
                                break;
                            }
                        }
                    }
                    if (found == null) {
                        continue;
                    }
                    if (!selector.endsWith(found) && (selector.indexOf('(') >= 0 || shape.methods().keySet().stream().filter(m -> m.startsWith(name(selector) + "(")).count() > 1)) {
                        set(a, "method", new ArrayList<>(List.of(found)));
                        translator.changed("hook on " + target + "." + selector, found);
                        changed = true;
                    }
                    int head = inject ? 0 : head(method, a);
                    if (head >= 0) {
                        changed |= hook(node, method, inject, head, shape, found);
                    }
                }
            }
        }
        return changed;
    }

    /** How many hooks in a mod's class take parameters their method does not have in this game. */
    static int unfit(ClassNode node, Index game) {
        List<String> targets = targets(node);
        if (targets.size() != 1 || game.get(targets.get(0)) == null) {
            return 0;
        }
        int unfit = 0;
        for (MethodNode method : node.methods) {
            for (AnnotationNode a : annotations(method.visibleAnnotations, method.invisibleAnnotations)) {
                Type[] takes = taken(method);
                if (a.desc.equals(MIXIN + "injection/Inject;") && takes != null && takes.length > 0 && value(a, "method") instanceof List<?> selectors
                        && selectors.size() == 1 && selectors.get(0) instanceof String selector && !selector.contains("*")) {
                    String start = name(selector) + Type.getMethodDescriptor(Type.VOID_TYPE, takes).replaceAll("V$", "");
                    unfit += game.get(targets.get(0)).methods().keySet().stream().anyMatch(m -> m.startsWith(start)) ? 0 : 1;
                }
            }
        }
        return unfit;
    }

    /** The class's method a hook names, as name and descriptor; null if that is not one certain method. */
    private String found(Index.Shape shape, String selector) {
        String text = selector.replaceFirst("^L[^;]+;", "");
        String name = name(text);
        if (shape.methods().containsKey(text)) {
            return text;
        }
        List<String> named = shape.methods().keySet().stream().filter(m -> m.startsWith(name + "(")
                && (shape.methods().get(m) & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) == 0).toList();
        if (named.size() == 1) {
            return named.get(0);
        }
        if (text.indexOf('(') < 0) {
            return null;
        }
        String desc = text.substring(name.length());
        if (named.isEmpty()) {
            String renamed = changes.renamed(translator.was(shape.name()), shape.name(), name, desc);
            return renamed != null && shape.methods().containsKey(renamed + desc) ? renamed + desc : null;
        }
        // Several of that name: the one that has all the old one had, and least besides.
        return named.stream().filter(m -> sources(Type.getArgumentTypes(m.substring(name.length())), Type.getArgumentTypes(desc)) != null)
                .min(shortest()).orElse(null);
    }

    private static Comparator<String> shortest() {
        return Comparator.comparingInt(m -> Type.getArgumentTypes(m.substring(m.indexOf('('))).length);
    }

    private static String name(String selector) {
        String text = selector.replaceFirst("^L[^;]+;", "");
        return text.indexOf('(') < 0 ? text : text.substring(0, text.indexOf('('));
    }

    /** What a hook takes of its method's parameters: those before the callback. */
    private static Type[] taken(MethodNode hook) {
        Type[] all = Type.getArgumentTypes(hook.desc);
        for (int i = 0; i < all.length; i++) {
            if (all[i].getSort() == Type.OBJECT && all[i].getInternalName().startsWith(CALLBACK)) {
                return Arrays.copyOf(all, i);
            }
        }
        return null;
    }

    /** For each of {@code wanted} the place in {@code given} it comes from, each used once; null if one has none. */
    private int[] sources(Type[] given, Type[] wanted) {
        int[] from = places(given, wanted);
        return Arrays.stream(from).anyMatch(i -> i < 0) ? null : from;
    }

    private int[] places(Type[] given, Type[] wanted) {
        int[] from = new int[wanted.length];
        boolean[] used = new boolean[given.length];
        Arrays.fill(from, -1);
        for (int pass = 0; pass < 2; pass++) { // the very same type first
            for (int i = 0; i < wanted.length; i++) {
                for (int g = 0; g < given.length && from[i] < 0; g++) {
                    if (!used[g] && (pass == 0 ? given[g].equals(wanted[i]) : changes.related(given[g], wanted[i])
                            && !given[g].getInternalName().equals("java/lang/Object"))) {
                        from[i] = g;
                        used[g] = true;
                    }
                }
            }
        }
        return from;
    }

    /** How many parameters a hook on one value has before those of the method it is in; -1: not such a hook. */
    private static int head(MethodNode hook, AnnotationNode a) {
        Type[] all = Type.getArgumentTypes(hook.desc);
        return switch (a.desc) {
            case MIXIN + "injection/ModifyVariable;", EXTRAS + "ModifyReturnValue;", EXTRAS + "ModifyExpressionValue;" -> 1;
            case EXTRAS + "wrapoperation/WrapOperation;" -> Arrays.asList(all).indexOf(Type.getObjectType(EXTRAS.substring(1) + "wrapoperation/Operation")) + 1;
            default -> -1;
        };
    }

    /** The method's own parameters such a hook asks for: from {@code head} on, up to what it marks as something else ({@code @Local}). */
    private static Type[] asked(MethodNode hook, int head) {
        Type[] all = Type.getArgumentTypes(hook.desc);
        int end = head;
        while (end < all.length && !marked(hook.visibleParameterAnnotations, all.length, end) && !marked(hook.invisibleParameterAnnotations, all.length, end)) {
            end++;
        }
        return Arrays.copyOfRange(all, head, end);
    }

    private static boolean marked(List<AnnotationNode>[] of, int parameters, int i) {
        int at = of == null ? -1 : i - (parameters - of.length); // leading ones may be left out
        return at >= 0 && of[at] != null && !of[at].isEmpty();
    }

    private boolean hook(ClassNode node, MethodNode method, boolean inject, int head, Index.Shape shape, String found) {
        Type[] takes = inject ? taken(method) : asked(method, head);
        String desc = found.substring(found.indexOf('('));
        Type[] given = Type.getArgumentTypes(desc);
        boolean fixed = (method.access & Opcodes.ACC_STATIC) != 0;
        boolean wasFixed = fixed;
        boolean needsFixed = (shape.methods().get(found) & Opcodes.ACC_STATIC) != 0;
        Type[] all = Type.getArgumentTypes(method.desc);
        Type callback = Type.getObjectType(CALLBACK + (Type.getReturnType(desc) == Type.VOID_TYPE ? "" : "Returnable"));
        boolean fits = takes != null && (takes.length == 0 || Arrays.equals(takes, inject || takes.length > given.length ? given : Arrays.copyOf(given, takes.length)))
                && (!inject || all[takes.length].equals(callback));
        if (takes == null || fits && (fixed || !needsFixed)) {
            return false;
        }
        String what = "hook " + method.name + " on " + shape.name() + "." + found;
        int[] from = takes.length == 0 ? new int[0] : places(given, takes);
        int[] slots = Translator.slots(all, fixed ? 0 : 1);
        // A method that has come to answer something hands out a callback that is one of the plain kind too.
        boolean possible = !inject || all[takes.length].equals(callback) || callback.getInternalName().endsWith("Returnable");
        for (int i = 0; i < from.length; i++) {
            possible &= from[i] >= 0 || !uses(method, slots[head + i]);
        }
        if (!fixed && needsFixed) {
            possible &= !uses(method, 0);
        }
        if (!possible) {
            translator.lost(what);
            node.methods.remove(method);
            return true;
        }
        if (!fixed && needsFixed) { // nothing in it needs the object
            method.access |= Opcodes.ACC_STATIC;
            for (AbstractInsnNode i : method.instructions) {
                if (i instanceof VarInsnNode v) {
                    v.var--;
                } else if (i instanceof IincInsnNode v) {
                    v.var--;
                }
            }
            method.localVariables = null;
            method.visibleLocalVariableAnnotations = null;
            method.invisibleLocalVariableAnnotations = null;
            fixed = true;
        }
        Type[] passed = takes.length == 0 ? new Type[0] : given;
        int end = head + takes.length, shift = passed.length - takes.length;
        Type[] now = Stream.of(Arrays.copyOf(all, head), passed, Arrays.copyOfRange(all, end, all.length)).flatMap(Arrays::stream).toArray(Type[]::new);
        if (inject) {
            now[passed.length] = callback;
        }
        Type answer = Type.getReturnType(method.desc);
        MethodNode m = new MethodNode(fixed ? PRIVATE_STATIC : method.access, method.name, Type.getMethodDescriptor(answer, now), null, null);
        int[] places = Translator.slots(now, fixed ? 0 : 1);
        if (!fixed) {
            m.visitVarInsn(Opcodes.ALOAD, 0);
        }
        for (int i = 0; i < all.length; i++) {
            int source = i < head ? i : i >= end ? i + shift : from[i - head] < 0 ? -1 : head + from[i - head];
            if (source >= 0) {
                translator.load(m, now[source], places[source], all[i]);
            } else {
                m.visitInsn(switch (all[i].getSort()) {
                    case Type.LONG -> Opcodes.LCONST_0;
                    case Type.FLOAT -> Opcodes.FCONST_0;
                    case Type.DOUBLE -> Opcodes.DCONST_0;
                    case Type.OBJECT, Type.ARRAY -> Opcodes.ACONST_NULL;
                    default -> Opcodes.ICONST_0;
                });
            }
        }
        String inner = method.name + "$copperbrew";
        m.visitMethodInsn(fixed ? Opcodes.INVOKESTATIC : Opcodes.INVOKEVIRTUAL, node.name, inner, method.desc, (node.access & Opcodes.ACC_INTERFACE) != 0);
        m.visitInsn(answer.getOpcode(Opcodes.IRETURN));
        m.visitMaxs(0, 0);
        m.visibleAnnotations = method.visibleAnnotations;
        m.invisibleAnnotations = method.invisibleAnnotations;
        m.visibleParameterAnnotations = moved(method.visibleParameterAnnotations, head, end, shift, now.length);
        m.invisibleParameterAnnotations = moved(method.invisibleParameterAnnotations, head, end, shift, now.length);
        if (m.visibleParameterAnnotations != null) {
            m.visibleAnnotableParameterCount = now.length;
        }
        if (m.invisibleParameterAnnotations != null) {
            m.invisibleAnnotableParameterCount = now.length;
        }
        method.name = inner;
        method.access = method.access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED) | Opcodes.ACC_PRIVATE;
        method.visibleAnnotations = null;
        method.invisibleAnnotations = null;
        method.visibleParameterAnnotations = null;
        method.invisibleParameterAnnotations = null;
        method.visibleAnnotableParameterCount = 0;
        method.invisibleAnnotableParameterCount = 0;
        node.methods.add(m);
        translator.changed(what, m.desc + (fixed != wasFixed ? " static" : ""));
        return true;
    }

    private static List<AnnotationNode>[] moved(List<AnnotationNode>[] of, int head, int end, int shift, int length) {
        if (of == null) {
            return null;
        }
        List<AnnotationNode>[] out = Arrays.copyOf(of, length);
        Arrays.fill(out, null);
        // The lists may leave out leading parameters the compiler made.
        for (int i = 0; i < of.length; i++) {
            if ((i < head || i >= end) && i + (i < head ? 0 : shift) < length) {
                out[i + (i < head ? 0 : shift)] = of[i];
            }
        }
        return out;
    }

    private static boolean uses(MethodNode method, int slot) {
        for (AbstractInsnNode i : method.instructions) {
            if (i instanceof VarInsnNode v && v.var == slot || i instanceof IincInsnNode n && n.var == slot) {
                return true;
            }
        }
        return false;
    }

    /** Fields and methods the patch only names, to use the class's own: those not there go through the translator. */
    private boolean borrowed(ClassNode node, Index.Shape shape) {
        List<String> gone = new ArrayList<>();
        for (FieldNode f : List.copyOf(node.fields)) {
            if (shadow(f.visibleAnnotations, f.invisibleAnnotations) && !f.desc.equals(shape.fieldTypes().get(f.name))) {
                gone.add(f.name);
                node.fields.remove(f);
            }
        }
        for (MethodNode m : List.copyOf(node.methods)) {
            if (shadow(m.visibleAnnotations, m.invisibleAnnotations) && !shape.methods().containsKey(m.name.replaceFirst("^shadow\\$", "") + m.desc)) {
                gone.add(m.name + m.desc);
                node.methods.remove(m);
            }
        }
        for (MethodNode m : gone.isEmpty() ? List.<MethodNode>of() : node.methods) {
            for (AbstractInsnNode i : m.instructions) {
                if (i instanceof FieldInsnNode f && f.owner.equals(node.name) && gone.contains(f.name)) {
                    f.owner = shape.name();
                } else if (i instanceof MethodInsnNode c && c.owner.equals(node.name) && gone.contains(c.name + c.desc)) {
                    c.owner = shape.name();
                    c.name = c.name.replaceFirst("^shadow\\$", "");
                }
            }
        }
        return !gone.isEmpty();
    }

    private static boolean shadow(List<AnnotationNode> visible, List<AnnotationNode> invisible) {
        return annotations(visible, invisible).stream().anyMatch(a -> a.desc.equals(MIXIN + "Shadow;") && value(a, "aliases") == null);
    }

    /** One way in that leads nowhere would take the others of its patch with it. */
    private boolean accessors(ClassNode node, Index.Shape shape) {
        return node.methods.removeIf(m -> {
            for (AnnotationNode a : annotations(m.visibleAnnotations, m.invisibleAnnotations)) {
                boolean field = a.desc.equals(MIXIN + "gen/Accessor;");
                if (!field && !a.desc.equals(MIXIN + "gen/Invoker;")) {
                    continue;
                }
                String name = value(a, "value") instanceof String s && !s.isEmpty() ? s : m.name.replaceFirst("^(get|set|is|call|invoke|new|create)(?=[A-Z])", "");
                String small = Character.toLowerCase(name.charAt(0)) + name.substring(1);
                boolean there;
                if (field) {
                    Type[] takes = Type.getArgumentTypes(m.desc);
                    String type = (takes.length == 1 ? takes[0] : Type.getReturnType(m.desc)).getDescriptor();
                    there = Stream.of(name, small, name.toUpperCase(java.util.Locale.ROOT)).anyMatch(n -> type.equals(shape.fieldTypes().get(n)));
                } else {
                    String made = "<init>" + m.desc.substring(0, m.desc.indexOf(')') + 1) + "V";
                    there = shape.methods().containsKey(name + m.desc) || shape.methods().containsKey(small + m.desc)
                            || (m.access & Opcodes.ACC_STATIC) != 0 && shape.methods().containsKey(made);
                }
                if (!there) {
                    translator.lost("way in " + node.name + "." + m.name + m.desc + " to " + shape.name());
                    return true;
                }
            }
            return false;
        });
    }

    private static List<String> targets(ClassNode node) {
        List<String> targets = new ArrayList<>();
        for (AnnotationNode a : annotations(node.visibleAnnotations, node.invisibleAnnotations)) {
            if (a.desc.equals(MIXIN + "Mixin;")) {
                if (value(a, "value") instanceof List<?> types) {
                    types.forEach(t -> targets.add(((Type) t).getInternalName()));
                }
                if (value(a, "targets") instanceof List<?> names) {
                    names.forEach(n -> targets.add(((String) n).replace('.', '/')));
                }
            }
        }
        return targets;
    }

    private static List<AnnotationNode> annotations(List<AnnotationNode> visible, List<AnnotationNode> invisible) {
        List<AnnotationNode> all = new ArrayList<>(visible == null ? List.of() : visible);
        all.addAll(invisible == null ? List.of() : invisible);
        return all;
    }

    private static Object value(AnnotationNode a, String key) {
        for (int i = 0; a.values != null && i < a.values.size(); i += 2) {
            if (a.values.get(i).equals(key)) {
                return a.values.get(i + 1);
            }
        }
        return null;
    }

    private static void set(AnnotationNode a, String key, Object value) {
        a.values.set(a.values.indexOf(key) + 1, value);
    }
}
