package dev.copperbrew.translate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * Rewrites a mod made for an older Minecraft with Mojang's names (26.1 on) so that its code fits
 * the one Horizon plays: classes and members that moved or were renamed are followed
 * ({@link Changes}), and what is gone goes to Copperbrew's stand-ins ({@link Shims}). Nothing in it
 * knows any mod.
 *
 * <pre>java ... Translator OLD-CLASSPATH NEW-CLASSPATH SHIMS.jar GONE.jar IN.jar OUT.jar [IN.jar OUT.jar ...]</pre>
 *
 * All mods for one old version go in one run: they share GONE.jar, a library of the old classes
 * they use that the new game has no successor for, translated like them. A classpath is a file listing jars. What could not be translated is reported, one line each.
 */
public final class Translator {
    private final Changes changes;
    private final Index now;
    private final Shims shims;
    /** Stand-ins a class of a mod extends in place of one of the game's. */
    private final Map<String, String> parents = new HashMap<>();
    /** The mod's own classes, by their names in the mod, with their supertypes in old names. */
    private final Map<String, String> oldNames = new HashMap<>();
    /** What stayed missing, and how often. */
    private final Map<String, Integer> missing = new TreeMap<>();
    private final Map<String, String> renames = new TreeMap<>();
    /** The first class each was seen missing in, and the class being translated. */
    private final Map<String, String> callers = new HashMap<>();
    private String at;
    /** Of {@link Changes#carried}, those something translated so far names. */
    private final java.util.Set<String> used = new java.util.TreeSet<>();
    private final List<MethodNode> adapters = new ArrayList<>();
    /** Static fields of the new game by name, for constants that moved to another holder. */
    private final Map<String, List<Index.Shape>> constants = new HashMap<>();

    private Translator(Changes changes, Index shimIndex) {
        this.changes = changes;
        this.now = changes.now;
        this.shims = new Shims(shimIndex, now);
        changes.classes.forEach((a, b) -> oldNames.putIfAbsent(b, a));
        for (Index.Shape s : now.all()) {
            s.fields().forEach((f, access) -> {
                if ((access & Opcodes.ACC_STATIC) != 0 && (access & Opcodes.ACC_PUBLIC) != 0) {
                    constants.computeIfAbsent(f, k -> new ArrayList<>()).add(s);
                }
            });
        }
    }

    public static void main(String[] args) throws IOException {
        List<Path> before = classpath(args[0]);
        List<Path> after = classpath(args[1]);
        Index now = new Index(after);
        Index shims = new Index(List.of(Path.of(args[2])));
        shims.all().forEach(now::add);
        Changes changes = new Changes(new Index(before), now, known(Path.of(args[2]), ""));
        Translator translator = new Translator(changes, shims);
        translator.parents.putAll(known(Path.of(args[2]), "extends "));
        List<String> report = new ArrayList<>();
        changes.classes.forEach((a, b) -> report.add("class " + a + " -> " + b));
        java.util.Collections.sort(report);
        Files.write(Path.of(args[3] + ".classes.txt"), report);
        translator.carry();
        for (int i = 4; i + 1 < args.length; i += 2) {
            translator.learn(Files.readAllBytes(Path.of(args[i])));
        }
        for (int i = 4; i + 1 < args.length; i += 2) {
            translator.missing.clear();
            translator.renames.clear();
            byte[] jar = Files.readAllBytes(Path.of(args[i]));
            int[] unknown = translator.unknown(jar);
            if (unknown[0] > unknown[1]) {
                System.out.println(Path.of(args[i]).getFileName() + " is made for the new game already (" + unknown[0] + " unknown in the old, " + unknown[1] + " in the new)");
                Files.write(Path.of(args[i + 1]), jar);
                continue;
            }
            Files.write(Path.of(args[i + 1]), translator.jar(jar));
            System.out.println("translated " + Path.of(args[i]).getFileName() + ": " + translator.renames.size()
                    + " kinds of change, " + translator.missing.size() + " left");
            List<String> lines = new ArrayList<>();
            translator.missing.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue())
                    .forEach(e -> lines.add("left " + e.getValue() + " " + e.getKey() + "  in " + translator.callers.get(e.getKey())));
            translator.renames.forEach((a, b) -> lines.add("changed " + a + " -> " + b));
            Files.write(Path.of(args[i + 1] + ".txt"), lines);
        }
        Files.write(Path.of(args[3]), translator.gone());
    }

    /** How many of the game's classes and members the jar's code uses are not in the old game, and not in the new one. */
    private int[] unknown(byte[] jar) throws IOException {
        java.util.Set<String> uses = new java.util.HashSet<>();
        int[] unknown = new int[2];
        Index[] games = {changes.old, now};
        entries(jar, (name, data) -> {
            if (name.endsWith(".jar")) {
                int[] inside = unknown(data);
                unknown[0] += inside[0];
                unknown[1] += inside[1];
            } else if (name.endsWith(".class")) {
                ClassNode node = new ClassNode();
                new ClassReader(data).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                for (int g = 0; g < 2; g++) {
                    unknown[g] += Mixins.unfit(node, games[g]);
                }
                for (MethodNode method : node.methods) {
                    for (AbstractInsnNode i : method.instructions) {
                        String owner = i instanceof MethodInsnNode m ? m.owner : i instanceof FieldInsnNode f ? f.owner : i instanceof TypeInsnNode t ? t.desc : null;
                        // The old game's list has no libraries.
                        if (owner == null || !owner.matches("(net/minecraft|com/mojang/blaze3d|net/neoforged/neoforge)/.*")
                                || changes.old.get(owner) == null && now.get(owner) == null || !uses.add(owner + (i instanceof MethodInsnNode m ? m.name + m.desc : i instanceof FieldInsnNode f ? f.name : ""))) {
                            continue;
                        }
                        for (int g = 0; g < 2; g++) {
                            if (games[g].get(owner) == null || i instanceof MethodInsnNode m && games[g].methodOwner(owner, m.name + m.desc) == null
                                    || i instanceof FieldInsnNode f && games[g].fieldOwner(owner, f.name) == null) {
                                unknown[g]++;
                            }
                        }
                    }
                }
            }
        });
        return unknown;
    }

    /** The old classes that may come along, known as part of the new game. */
    private void carry() throws IOException {
        for (String old : changes.carried.values()) {
            now.add(renamed(changes.old.bytes(old)));
        }
    }

    /** A class's shape in new names. */
    private Index.Shape renamed(byte[] data) {
        ClassWriter mapped = new ClassWriter(0);
        new ClassReader(data).accept(new ClassRemapper(parents(mapped), changes.remapper), ClassReader.SKIP_CODE);
        return Index.read(mapped.toByteArray());
    }

    private ClassVisitor parents(ClassVisitor next) {
        return new ClassVisitor(Opcodes.ASM9, next) {
            private String was;
            private String is;

            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                was = superName;
                is = parents.getOrDefault(superName, superName);
                String[] own = interfaces == null ? null : java.util.Arrays.stream(interfaces).map(i -> parents.getOrDefault(i, i)).toArray(String[]::new);
                super.visit(version, access, name, was == is && java.util.Arrays.equals(own, interfaces) ? signature : null, is, own);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
                MethodVisitor code = super.visitMethod(access, name, desc, signature, exceptions);
                return was == is ? code : new MethodVisitor(Opcodes.ASM9, code) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean itf) {
                        super.visitMethodInsn(opcode, opcode == Opcodes.INVOKESPECIAL && owner.equals(was) ? is : owner, name, desc, itf);
                    }
                };
            }
        };
    }

    /** A library of the old classes used so far, and of those they use. */
    private byte[] gone() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            write(out, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nFMLModType: GAMELIBRARY\nAutomatic-Module-Name: copperbrew.gone\n"
                    .getBytes(StandardCharsets.UTF_8));
            java.util.Set<String> written = new java.util.HashSet<>();
            while (written.size() < used.size()) {
                for (String name : List.copyOf(used)) {
                    if (written.add(name)) {
                        write(out, name + ".class", type(changes.old.bytes(changes.carried.get(name))));
                    }
                }
            }
            System.out.println("old classes that come along: " + written.size());
        }
        return bytes.toByteArray();
    }

    private static void write(ZipOutputStream out, String name, byte[] data) throws IOException {
        ZipEntry e = new ZipEntry(name);
        e.setTime(0);
        out.putNextEntry(e);
        out.write(data);
        out.closeEntry();
    }

    /**
     * The stand-ins' {@code classes.txt}: old class, new class, where a comparison cannot tell; and,
     * after "extends", what a mod's class extends in place of a class of the game.
     */
    private static Map<String, String> known(Path shims, String kind) throws IOException {
        Map<String, String> known = new HashMap<>();
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(shims.toFile())) {
            ZipEntry list = zip.getEntry("classes.txt");
            if (list != null) {
                for (String line : new String(zip.getInputStream(list).readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                    String[] pair = line.startsWith(kind) ? line.substring(kind.length()).split(" ") : new String[0];
                    if (pair.length == 2) {
                        known.put(pair[0], pair[1]);
                    }
                }
            }
        }
        return known;
    }

    private static List<Path> classpath(String file) throws IOException {
        List<Path> jars = new ArrayList<>();
        for (String entry : Files.readString(Path.of(file)).strip().split("[;\\r\\n]+")) {
            jars.add(Path.of(entry));
        }
        return jars;
    }

    // --- jars ---

    private interface Entry {
        void take(String name, byte[] data) throws IOException;
    }

    private static void entries(byte[] jar, Entry each) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(jar))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                each.take(e.getName(), in.readAllBytes());
            }
        }
    }

    /** The mod's own classes join both games' indexes, so what they inherit and override is known. */
    private void learn(byte[] jar) throws IOException {
        entries(jar, (name, data) -> {
            if (name.endsWith(".jar")) {
                learn(data);
            } else if (name.endsWith(".class") && !name.startsWith("META-INF/")) {
                Index.Shape shape = Index.read(data);
                if (now.get(shape.name()) != null) {
                    return;
                }
                changes.old.add(shape);
                now.add(renamed(data));
            }
        });
    }

    private byte[] jar(byte[] jar) throws IOException {
        java.util.Set<String[]> outer = opened;
        opened = new java.util.TreeSet<>(java.util.Arrays::compare);
        Map<String, byte[]> last = new TreeMap<>();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(jar.length);
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            java.util.Set<String> seen = new java.util.HashSet<>();
            entries(jar, (name, data) -> {
                if (!seen.add(name) || name.matches("META-INF/[^/]+\\.(SF|RSA|DSA|EC)")) {
                    return; // signatures the changed classes no longer match
                }
                if (name.endsWith("/")) { // some mods look for their classes by folder
                    write(out, name, data);
                    return;
                }
                if (name.equals("fabric.mod.json") || name.equals("META-INF/neoforge.mods.toml") || name.endsWith(".cfg")
                        || WIDENERS.matcher(name).matches()) {
                    last.put(name, text(name, data));
                    return;
                }
                byte[] translated = name.endsWith(".jar") ? jar(data)
                        : name.endsWith(".class") && !name.startsWith("META-INF/versions/") ? type(data) : text(name, data);
                write(out, name, translated);
            });
            open(last);
            for (var e : last.entrySet()) {
                write(out, e.getKey(), e.getValue());
            }
        }
        opened = outer;
        return bytes.toByteArray();
    }

    /** What the jar's code uses that only the game itself may now: {owner, name, descriptor} of each, "-" for one written to. */
    private java.util.Set<String[]> opened;

    private static final Pattern WIDENERS = Pattern.compile("(?i).*\\.(accesswidener|classtweaker|aw|ct)");
    private static final Pattern WIDENER = Pattern.compile("\"accessWidener\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern TRANSFORMER = Pattern.compile("\\[\\[accessTransformers\\]\\]\\s*file\\s*=\\s*[\"']([^\"']+)[\"']");

    /** Asks the loader to open what the mod uses, in the mod's own list or a new one. */
    private void open(Map<String, byte[]> files) {
        StringBuilder widener = new StringBuilder("\n");
        StringBuilder transformer = new StringBuilder("\n");
        for (String[] o : opened) {
            boolean method = o[2].startsWith("(");
            String kind = o[1].isEmpty() ? "class " + o[0] : (method ? "method " : "field ") + o[0] + " " + o[1] + " " + o[2];
            widener.append("accessible ").append(kind).append('\n').append(o[3].isEmpty() ? "" : "mutable " + kind + "\n");
            transformer.append(o[3].isEmpty() ? "public " : "public-f ").append(o[0].replace('/', '.'))
                    .append(o[1].isEmpty() ? "" : " " + o[1] + (method ? o[2] : "")).append('\n');
        }
        byte[] fabric = files.get("fabric.mod.json");
        if (!opened.isEmpty() && fabric != null) {
            String json = new String(fabric, StandardCharsets.UTF_8);
            Matcher m = WIDENER.matcher(json);
            boolean has = m.find();
            String list = has ? m.group(1) : "copperbrew.accesswidener";
            if (!has) {
                files.put("fabric.mod.json", json.replaceFirst("\\{", "{\"accessWidener\": \"" + list + "\",").getBytes(StandardCharsets.UTF_8));
            }
            if (has && !files.containsKey(list)) {
                System.out.println("  its list " + list + " has a name of its own: what 26.3 locked stays locked");
                return;
            }
            files.merge(list, ("accessWidener v2 official" + widener).getBytes(StandardCharsets.UTF_8), (a, b) -> joined(a, widener));
        }
        byte[] neoforge = files.get("META-INF/neoforge.mods.toml");
        if (!opened.isEmpty() && neoforge != null) {
            Matcher m = TRANSFORMER.matcher(new String(neoforge, StandardCharsets.UTF_8));
            files.merge(m.find() ? m.group(1) : "META-INF/accesstransformer.cfg",
                    transformer.toString().getBytes(StandardCharsets.UTF_8), (a, b) -> joined(a, transformer));
        }
    }

    private static byte[] joined(byte[] list, CharSequence more) {
        return (new String(list, StandardCharsets.UTF_8) + more).getBytes(StandardCharsets.UTF_8);
    }

    /** Notes a member, or a class (no name), of the game the class may not use as it is. */
    private void use(String owner, String name, String desc, boolean written) {
        if (!games(owner) || owner.startsWith(Changes.GONE) || opened == null) {
            return;
        }
        String in = name.isEmpty() ? owner : desc.startsWith("(") ? now.methodOwner(owner, name + desc) : now.fieldOwner(owner, name);
        Index.Shape shape = in == null || !games(in) ? null : now.get(in);
        if (shape == null) {
            return;
        }
        Integer access = name.isEmpty() ? Integer.valueOf(shape.access()) : desc.startsWith("(") ? shape.methods().get(name + desc) : shape.fields().get(name);
        boolean may = (access & Opcodes.ACC_PUBLIC) != 0 || (access & Opcodes.ACC_PROTECTED) != 0 && now.isA(at, in);
        boolean locked = written && (access & Opcodes.ACC_FINAL) != 0;
        if (!may || locked) {
            opened.add(new String[] {in, name, desc, locked ? "-" : ""});
        }
    }

    /** Notes everything of the game's a class uses, once it is translated. */
    private void uses(ClassNode node) {
        for (MethodNode method : node.methods) {
            for (AbstractInsnNode i : method.instructions) {
                if (i instanceof MethodInsnNode m) {
                    use(m.owner, "", "", false);
                    use(m.owner, m.name, m.desc, false);
                } else if (i instanceof FieldInsnNode f) {
                    use(f.owner, "", "", false);
                    use(f.owner, f.name, f.desc, f.getOpcode() == Opcodes.PUTFIELD || f.getOpcode() == Opcodes.PUTSTATIC);
                } else if (i instanceof TypeInsnNode t) {
                    use(t.desc, "", "", false);
                } else if (i instanceof InvokeDynamicInsnNode d) {
                    for (Object arg : d.bsmArgs) {
                        if (arg instanceof Handle h) {
                            use(h.getOwner(), "", "", false);
                            use(h.getOwner(), h.getName(), h.getDesc(), false);
                        }
                    }
                }
            }
        }
    }

    /**
     * Access transformers and wideners name classes too. A mod's list of what it needs asks for the
     * old game and mods made for it: any version of those will do, since this is what makes them fit.
     * A mixin whose place in Minecraft is gone is left out, rather than ending the game.
     */
    private byte[] text(String name, byte[] data) {
        if (name.equals("META-INF/neoforge.mods.toml")) {
            return new String(data, StandardCharsets.UTF_8).replaceAll("(?m)^(\\s*versionRange\\s*=\\s*)([\"']).*?\\2", "$1\"[0,)\"")
                    .getBytes(StandardCharsets.UTF_8);
        }
        if (name.equals("fabric.mod.json")) {
            return Pattern.compile("\"depends\"\\s*:\\s*\\{[^}]*\\}").matcher(new String(data, StandardCharsets.UTF_8))
                    .replaceAll(m -> Matcher.quoteReplacement(m.group().replaceAll("(\"[^\"]+\"\\s*:\\s*)(\"[^\"]*\"|\\[[^\\]]*\\])", "$1\"*\"")))
                    .getBytes(StandardCharsets.UTF_8);
        }
        if (name.endsWith(".json") && name.indexOf('/') < 0) {
            String json = new String(data, StandardCharsets.UTF_8);
            return !json.contains("\"package\"") ? data : json.replaceAll("\"required\"\\s*:\\s*true", "\"required\": false")
                    .replaceAll("\"defaultRequire\"\\s*:\\s*\\d+", "\"defaultRequire\": 0").getBytes(StandardCharsets.UTF_8);
        }
        if (WIDENERS.matcher(name).matches()) {
            return names(new String(data, StandardCharsets.UTF_8), "[\\w$]+(?:/[\\w$]+)+", '/').getBytes(StandardCharsets.UTF_8);
        }
        if (name.startsWith("META-INF/") && name.endsWith(".cfg")) {
            String text = names(new String(data, StandardCharsets.UTF_8), "[\\w$]+(?:\\.[\\w$]+)+", '.');
            return names(text, "[\\w$]+(?:/[\\w$]+)+", '/').getBytes(StandardCharsets.UTF_8);
        }
        return data;
    }

    private String names(String text, String pattern, char separator) {
        Matcher m = Pattern.compile(pattern).matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String moved = changes.classes.get(m.group().replace(separator, '/'));
            m.appendReplacement(out, Matcher.quoteReplacement(moved == null ? m.group() : moved.replace('/', separator)));
        }
        return m.appendTail(out).toString();
    }

    // --- classes ---

    private byte[] type(byte[] data) {
        ClassNode node = new ClassNode();
        new ClassReader(data).accept(new ClassRemapper(parents(node), new Remapper(Opcodes.ASM9) {
            @Override
            public String map(String name) {
                String moved = changes.remapper.map(name);
                if (moved != null && moved.startsWith(Changes.GONE)) {
                    used.add(moved);
                }
                return moved;
            }

            /** Mixin's targets are written as text. */
            @Override
            public Object mapValue(Object value) {
                return super.mapValue(value instanceof String s ? target(s) : value);
            }
        }), 0);
        at = node.name;
        adapters.clear();
        boolean changed = becameInterface(node) | new Mixins(this, changes).repair(node);
        for (MethodNode method : node.methods) {
            changed |= code(node, method);
        }
        overrides(node);
        node.methods.addAll(adapters);
        changed |= !adapters.isEmpty();
        uses(node);
        ClassWriter out = new ClassWriter(changed ? ClassWriter.COMPUTE_MAXS : 0);
        node.accept(out);
        return out.toByteArray();
    }

    /** What the class extends is an interface now: it implements that, and extends Object. */
    private boolean becameInterface(ClassNode node) {
        Index.Shape parent = node.superName == null || (node.access & Opcodes.ACC_INTERFACE) != 0 ? null : now.get(node.superName);
        if (parent == null || !parent.isInterface()) {
            return false;
        }
        for (MethodNode method : node.methods) {
            for (AbstractInsnNode i : method.instructions) {
                if (method.name.equals("<init>") && i instanceof MethodInsnNode call && call.name.equals("<init>") && call.owner.equals(node.superName)
                        && call.desc.equals("()V")) {
                    call.owner = "java/lang/Object";
                    call.itf = false;
                }
            }
        }
        node.interfaces.add(node.superName);
        node.superName = "java/lang/Object";
        return true;
    }

    private static final Pattern TARGET = Pattern.compile("L[\\w$]+(?:/[\\w$]+)+;");

    private String target(String text) {
        if (text.indexOf('/') < 0 || text.indexOf(';') < 0) {
            return text;
        }
        Matcher m = TARGET.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String name = m.group().substring(1, m.group().length() - 1);
            m.appendReplacement(out, Matcher.quoteReplacement("L" + changes.classes.getOrDefault(name, name) + ";"));
        }
        return m.appendTail(out).toString();
    }

    static boolean games(String owner) {
        return owner != null && (owner.startsWith("net/minecraft/") || owner.startsWith(Changes.GONE) || owner.startsWith("com/mojang/") || owner.startsWith("net/neoforged/")
                || owner.startsWith("net/fabricmc/") || owner.startsWith("net/minecraftforge/"));
    }

    String was(String owner) {
        return changes.old.get(owner) != null && !oldNames.containsKey(owner) ? owner : oldNames.getOrDefault(owner, owner);
    }

    void changed(String what, String to) {
        renames.put(what, to);
    }

    void lost(String what) {
        // What only writes a mod's data files at development never runs in a game.
        if (now.lineage(at).stream().noneMatch(c -> c.startsWith("net/minecraft/data/"))) {
            missing.merge(what, 1, Integer::sum);
            callers.putIfAbsent(what, at);
        }
    }

    private static final String OLD_TYPE = "dev/copperbrew/compat/OldType";

    private boolean code(ClassNode type, MethodNode method) {
        boolean changed = false;
        for (AbstractInsnNode at : method.instructions.toArray()) {
            if (at instanceof MethodInsnNode call) {
                changed |= keys(method.instructions, call) | call(method.instructions, call);
            } else if (at instanceof FieldInsnNode field) {
                changed |= field(method.instructions, field);
            } else if (at instanceof InvokeDynamicInsnNode dynamic) {
                for (int i = 0; i < dynamic.bsmArgs.length; i++) {
                    if (dynamic.bsmArgs[i] instanceof Handle handle) {
                        Handle moved = handle(handle);
                        changed |= moved != handle;
                        dynamic.bsmArgs[i] = moved;
                    }
                }
            } else if (at instanceof TypeInsnNode t && games(t.desc) && now.get(t.desc) == null) {
                lost("class " + t.desc);
            } else if (at.getOpcode() == Opcodes.CHECKCAST && now.isA(((TypeInsnNode) at).desc, OLD_TYPE)) {
                // The registry holds the type's codec.
                method.instructions.insertBefore(at, new MethodInsnNode(Opcodes.INVOKESTATIC, OLD_TYPE, "cast",
                        "(Ljava/lang/Object;)Ljava/lang/Object;", true));
                changed = true;
            }
        }
        return changed;
    }

    /** What a missing method goes to: {opcode or -1 for a cast after, owner, name, descriptor}. */
    private record To(int opcode, String owner, String name, String desc) {
    }

    private To resolve(int opcode, String owner, String name, String desc) {
        boolean fixed = opcode == Opcodes.INVOKESTATIC;
        String[] shim = fixed ? shims.inherited("", owner, name, desc) : shims.instance(name, owner, desc);
        if (shim != null) {
            return new To(Opcodes.INVOKESTATIC, shim[0], shim[1], shim[2]);
        }
        String fits = changes.accepting(owner, name, desc);
        if (fits != null) {
            return new To(opcode, owner, name, fits.substring(name.length()));
        }
        String renamed = changes.renamed(was(owner), owner, name, desc);
        return renamed != null ? new To(opcode, owner, renamed, desc) : adapted(opcode, owner, name, desc);
    }

    /**
     * A method that takes more now, or something more particular: a small method of the calling
     * class passes on what the mod gave, cast, with the stand-ins' {@code default_Type} for the rest.
     */
    private To adapted(int opcode, String owner, String name, String desc) {
        Type[] given = Type.getArgumentTypes(desc);
        Type gives = Type.getReturnType(desc);
        for (String[] candidate : changes.named(owner, name)) {
            Type[] wanted = Type.getArgumentTypes(candidate[1]);
            int[] from = changes.match(given, wanted);
            boolean fixed = (now.get(candidate[0]).methods().get(name + candidate[1]) & Opcodes.ACC_STATIC) != 0;
            boolean fits = from != null && fixed == (opcode == Opcodes.INVOKESTATIC) && changes.returns(Type.getReturnType(candidate[1]), gives);
            for (int i = 0; fits && i < wanted.length; i++) {
                fits = from[i] >= 0 || shims.fixed("default_" + Shims.simple(wanted[i].getClassName().replace('.', '/')), "()V") != null;
            }
            if (!fits) {
                continue;
            }
            boolean special = opcode == Opcodes.INVOKESPECIAL;
            boolean receiver = !fixed && !special;
            String through = "copperbrew$" + name + "$" + adapters.size();
            MethodNode m = new MethodNode((special ? 0 : Opcodes.ACC_STATIC) | Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC, through,
                    receiver ? Type.getMethodDescriptor(gives, before(Type.getObjectType(owner), given)) : desc, null, null);
            if (!fixed) {
                m.visitVarInsn(Opcodes.ALOAD, 0);
            }
            int[] slots = slots(given, fixed ? 0 : 1);
            for (int i = 0; i < wanted.length; i++) {
                if (from[i] < 0) {
                    String[] value = shims.fixed("default_" + Shims.simple(wanted[i].getClassName().replace('.', '/')), "()V");
                    m.visitMethodInsn(Opcodes.INVOKESTATIC, value[0], value[1], value[2], false);
                } else {
                    load(m, given[from[i]], slots[from[i]], wanted[i]);
                }
            }
            boolean itf = now.get(owner).isInterface();
            m.visitMethodInsn(special || fixed ? opcode : itf ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKEVIRTUAL, owner, name, candidate[1], itf);
            fit(m.instructions, m.instructions.getLast(), Type.getReturnType(candidate[1]), gives);
            m.visitInsn(gives.getOpcode(Opcodes.IRETURN));
            m.visitMaxs(0, 0);
            adapters.add(m);
            return new To(special ? Opcodes.INVOKESPECIAL : Opcodes.INVOKESTATIC, at, through, m.desc);
        }
        return null;
    }

    private static Type[] before(Type first, Type[] rest) {
        Type[] all = new Type[rest.length + 1];
        all[0] = first;
        System.arraycopy(rest, 0, all, 1, rest.length);
        return all;
    }

    static int[] slots(Type[] types, int first) {
        int[] slots = new int[types.length];
        for (int i = 0; i < types.length; i++) {
            slots[i] = first;
            first += types[i].getSize();
        }
        return slots;
    }

    void load(MethodNode m, Type is, int slot, Type wanted) {
        m.visitVarInsn(is.getOpcode(Opcodes.ILOAD), slot);
        if (!is.equals(wanted) && !now.isA(is.getInternalName(), wanted.getInternalName())) {
            m.visitTypeInsn(Opcodes.CHECKCAST, wanted.getInternalName());
        }
    }

    /** The game now calls a method the mod overrides with more, or more particular, parameters: one that passes them on. */
    private MethodNode passing(ClassNode node, MethodNode method) {
        Type[] wanted = Type.getArgumentTypes(method.desc);
        for (String[] candidate : changes.named(node.name, method.name)) {
            Index.Shape shape = now.get(candidate[0]);
            int access = shape.methods().get(method.name + candidate[1]);
            Type[] given = Type.getArgumentTypes(candidate[1]);
            if (!games(candidate[0]) || (access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) != 0
                    || !changes.related(Type.getReturnType(method.desc), Type.getReturnType(candidate[1]))
                    || node.methods.stream().anyMatch(m -> m.name.equals(method.name) && m.desc.equals(candidate[1]))) {
                continue;
            }
            int[] from = new int[wanted.length];
            int next = 0;
            for (int i = 0; i < wanted.length; i++) {
                while (next < given.length && !changes.related(given[next], wanted[i])) {
                    next++;
                }
                from[i] = next++;
            }
            if (next > given.length) {
                continue;
            }
            MethodNode m = new MethodNode(method.access & ~(Opcodes.ACC_ABSTRACT | Opcodes.ACC_FINAL), method.name, candidate[1], null, null);
            m.visitVarInsn(Opcodes.ALOAD, 0);
            int[] slots = slots(given, 1);
            for (int i = 0; i < wanted.length; i++) {
                load(m, given[from[i]], slots[from[i]], wanted[i]);
            }
            boolean itf = (node.access & Opcodes.ACC_INTERFACE) != 0;
            m.visitMethodInsn(itf ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKEVIRTUAL, node.name, method.name, method.desc, itf);
            fit(m.instructions, m.instructions.getLast(), Type.getReturnType(method.desc), Type.getReturnType(candidate[1]));
            m.visitInsn(Type.getReturnType(candidate[1]).getOpcode(Opcodes.IRETURN));
            m.visitMaxs(0, 0);
            return m;
        }
        return null;
    }

    private static final String KEYS = "dev/copperbrew/compat/OldKeys";
    /** What gives the mod a key's number (or a mouse button's, or modifiers), and what makes that the old one. */
    private static final Map<String, String> KEY_NUMBERS = Map.ofEntries(
            Map.entry("net/minecraft/client/input/KeyEvent.key", "key"), Map.entry("net/minecraft/client/input/KeyEvent.input", "key"),
            Map.entry("net/minecraft/client/input/KeyEvent.modifiers", "modifiers"),
            Map.entry("net/minecraft/client/input/MouseButtonEvent.button", "mouse"), Map.entry("net/minecraft/client/input/MouseButtonEvent.input", "mouse"),
            Map.entry("net/minecraft/client/input/MouseButtonEvent.modifiers", "modifiers"),
            Map.entry("net/minecraft/client/input/MouseButtonInfo.button", "mouse"), Map.entry("net/minecraft/client/input/MouseButtonInfo.input", "mouse"),
            Map.entry("net/minecraft/client/input/MouseButtonInfo.modifiers", "modifiers"),
            Map.entry("net/neoforged/neoforge/client/event/InputEvent$Key.getKey", "key"),
            Map.entry("net/neoforged/neoforge/client/event/InputEvent$Key.getModifiers", "modifiers"),
            Map.entry("net/neoforged/neoforge/client/event/InputEvent$MouseButton.getButton", "mouse"),
            Map.entry("net/neoforged/neoforge/client/event/InputEvent$MouseButton.getModifiers", "modifiers"));

    /** Key numbers changed with 26.3 while the methods that take and give them stayed: they are changed on the way (compat's OldKeys). */
    private static boolean keys(InsnList code, MethodInsnNode call) {
        String gives = call.desc.equals("()I") ? KEY_NUMBERS.get(call.owner + "." + call.name) : null;
        if (gives != null) {
            code.insert(call, number(gives));
            return true;
        }
        if (call.owner.equals("com/mojang/blaze3d/platform/InputConstants$Key") && call.name.equals("getValue")) {
            call.setOpcode(Opcodes.INVOKESTATIC);
            call.owner = KEYS;
            call.name = "value";
            call.desc = "(Lcom/mojang/blaze3d/platform/InputConstants$Key;)I";
            return true;
        }
        if (call.owner.equals("com/mojang/blaze3d/platform/InputConstants$Type") && call.name.equals("getOrCreate")) {
            code.insertBefore(call, number("now"));
            return true;
        }
        if (!call.name.equals("<init>")) {
            return false;
        }
        boolean mouse = call.owner.equals("net/minecraft/client/input/MouseButtonInfo") && call.desc.equals("(II)V");
        boolean mapping = call.owner.equals("net/minecraft/client/KeyMapping");
        if (mouse || mapping && call.desc.endsWith("ILnet/minecraft/client/KeyMapping$Category;)V")) {
            if (mouse) {
                code.insertBefore(call, number("modifiersNow"));
            }
            code.insertBefore(call, new InsnNode(Opcodes.SWAP));
            code.insertBefore(call, number("now"));
            code.insertBefore(call, new InsnNode(Opcodes.SWAP));
            return true;
        }
        boolean event = call.owner.equals("net/minecraft/client/input/KeyEvent") && call.desc.equals("(III)V");
        if (event || mapping && call.desc.endsWith("ILnet/minecraft/client/KeyMapping$Category;I)V")) {
            if (event) {
                code.insertBefore(call, number("modifiersNow"));
            }
            // key, a, b -> a, b, key -> key, a, b
            code.insertBefore(call, new InsnNode(Opcodes.DUP2_X1));
            code.insertBefore(call, new InsnNode(Opcodes.POP2));
            code.insertBefore(call, number("now"));
            code.insertBefore(call, new InsnNode(Opcodes.DUP_X2));
            code.insertBefore(call, new InsnNode(Opcodes.POP));
            return true;
        }
        return false;
    }

    private static MethodInsnNode number(String what) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, KEYS, what, "(I)I", false);
    }

    private boolean call(InsnList code, MethodInsnNode call) {
        if (call.owner.startsWith("[") || now.get(call.owner) == null) {
            if (games(call.owner)) {
                lost("method " + call.owner + "." + call.name + call.desc);
            }
            return false;
        }
        String[] instead = call.getOpcode() == Opcodes.INVOKESTATIC ? shims.inherited("instead_", call.owner, call.name, call.desc) : null;
        if (instead != null) { // the same name and parameters for something else
            call.owner = instead[0];
            call.name = instead[1];
            call.desc = instead[2];
            call.itf = false;
            return true;
        }
        String found = now.methodOwner(call.owner, call.name + call.desc);
        boolean itf = now.get(call.owner).isInterface();
        if (found != null && !(call.name.equals("<init>") && !found.equals(call.owner)) || !unknown(call.owner)) {
            // A class that became an interface, or the other way round, is called the other way.
            boolean changed = call.itf != itf;
            call.itf = itf;
            if (call.getOpcode() == Opcodes.INVOKEVIRTUAL && itf) {
                call.setOpcode(Opcodes.INVOKEINTERFACE);
            } else if (call.getOpcode() == Opcodes.INVOKEINTERFACE && !itf) {
                call.setOpcode(Opcodes.INVOKEVIRTUAL);
            }
            return changed;
        }
        String was = call.owner + "." + call.name + call.desc;
        if (call.name.equals("<init>")) {
            String[] shim = shims.fixed("new_" + Shims.simple(call.owner), call.desc);
            if (shim == null || !construct(code, call, shim)) {
                lost("constructor " + call.owner + call.desc);
                return false;
            }
            renames.put(was, shim[0] + "." + shim[1]);
            return true;
        }
        To to = resolve(call.getOpcode(), call.owner, call.name, call.desc);
        if (to == null) {
            lost("method " + was);
            return false;
        }
        renames.put(was, to.owner + "." + to.name + to.desc);
        fit(code, call, Type.getReturnType(to.desc), Type.getReturnType(call.desc));
        call.setOpcode(to.opcode == Opcodes.INVOKESTATIC || to.opcode == Opcodes.INVOKESPECIAL ? to.opcode
                : itf ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKEVIRTUAL);
        call.owner = to.owner;
        call.name = to.name;
        call.desc = to.desc;
        call.itf = now.get(to.owner).isInterface();
        return true;
    }

    /** Whether something the class extends is not known: what it lacks may be there. */
    private boolean unknown(String owner) {
        return now.lineage(owner).stream().allMatch(c -> now.get(c) != null);
    }

    /** After {@code at}, what it leaves made into what the mod's code goes on with. */
    private void fit(InsnList code, AbstractInsnNode at, Type gives, Type wanted) {
        if (wanted.getSort() == Type.VOID) {
            if (gives.getSize() > 0) {
                code.insert(at, new InsnNode(gives.getSize() == 2 ? Opcodes.POP2 : Opcodes.POP));
            }
        } else if (!gives.equals(wanted) && wanted.getSort() >= Type.ARRAY
                && !(wanted.getSort() == Type.OBJECT && gives.getSort() == Type.OBJECT && now.isA(gives.getInternalName(), wanted.getInternalName()))) {
            code.insert(at, new TypeInsnNode(Opcodes.CHECKCAST, wanted.getInternalName()));
        }
    }

    /** {@code new X; dup; args; <init>} becomes {@code args; stand-in}: the matching {@code new} and {@code dup} go. */
    private boolean construct(InsnList code, MethodInsnNode call, String[] shim) {
        int nested = 0;
        for (AbstractInsnNode at = call.getPrevious(); at != null; at = at.getPrevious()) {
            if (at instanceof MethodInsnNode m && m.name.equals("<init>") && m.owner.equals(call.owner)) {
                nested++;
            } else if (at.getOpcode() == Opcodes.NEW && ((TypeInsnNode) at).desc.equals(call.owner) && nested-- == 0) {
                AbstractInsnNode dup = at.getNext();
                if (dup == null || dup.getOpcode() != Opcodes.DUP) {
                    return false;
                }
                code.remove(dup);
                code.remove(at);
                call.setOpcode(Opcodes.INVOKESTATIC);
                call.owner = shim[0];
                call.name = shim[1];
                call.desc = shim[2];
                call.itf = false;
                return true;
            }
        }
        return false; // a super(...) call: only the class itself could change that
    }

    private static final String HOLDER = "net/minecraft/core/Holder";

    private boolean field(InsnList code, FieldInsnNode field) {
        String was = field.owner + "." + field.name;
        if (now.get(field.owner) == null) {
            if (games(field.owner)) {
                lost("field " + was);
            }
            return false;
        }
        String[] instead = field.getOpcode() == Opcodes.GETSTATIC
                ? shims.fixed("instead_" + Shims.simple(field.owner) + "_static_" + field.name, "()V") : null;
        if (instead != null) { // the same name for something else
            code.set(field, new MethodInsnNode(Opcodes.INVOKESTATIC, instead[0], instead[1], instead[2], false));
            renames.put(was, instead[0] + "." + instead[1]);
            return true;
        }
        String found = now.fieldOwner(field.owner, field.name);
        if (found != null) {
            String type = now.get(found).fieldTypes().get(field.name);
            if (type.equals(field.desc)) {
                return false;
            }
            Type gives = Type.getType(type);
            Type wanted = Type.getType(field.desc);
            boolean get = field.getOpcode() == Opcodes.GETFIELD || field.getOpcode() == Opcodes.GETSTATIC;
            if (get && gives.getSort() == Type.OBJECT && wanted.getSort() == Type.OBJECT && (now.isA(gives.getInternalName(), wanted.getInternalName())
                    || now.isA(wanted.getInternalName(), gives.getInternalName()))) {
                fit(code, field, gives, wanted);
                field.desc = type;
                renames.put(was + " " + wanted, type);
                return true;
            }
            if (get && gives.getSort() == Type.OBJECT && wanted.getSort() == Type.OBJECT && now.isA(gives.getInternalName(), HOLDER)) {
                // A constant that is held by its registry now.
                code.insert(field, new MethodInsnNode(Opcodes.INVOKEINTERFACE, HOLDER, "value", "()Ljava/lang/Object;", true));
                fit(code, field.getNext(), Type.getObjectType("java/lang/Object"), wanted);
                field.desc = type;
                renames.put(was + " " + wanted, type);
                return true;
            }
        } else if (!unknown(field.owner)) {
            return false;
        }
        boolean fixed = field.getOpcode() == Opcodes.GETSTATIC || field.getOpcode() == Opcodes.PUTSTATIC;
        boolean get = field.getOpcode() == Opcodes.GETSTATIC || field.getOpcode() == Opcodes.GETFIELD;
        String takes = get ? "()" : "(" + field.desc + ")";
        String[] shim = fixed ? shims.fixed((get ? "get_" : "set_") + Shims.simple(field.owner) + "_static_" + field.name, takes + "V")
                : shims.instance((get ? "get_" : "set_") + field.name, field.owner, takes + "V");
        if (shim != null) {
            MethodInsnNode call = new MethodInsnNode(Opcodes.INVOKESTATIC, shim[0], shim[1], shim[2], false);
            code.set(field, call);
            fit(code, call, Shims.returned(shim), get ? Type.getType(field.desc) : Type.VOID_TYPE);
            renames.put(was, shim[0] + "." + shim[1]);
            return true;
        }
        if (field.getOpcode() == Opcodes.GETSTATIC) {
            // The class has a stand-in, but the game still keeps this in the old place.
            Index.Shape before = now.get(was(field.owner));
            if (before != null && field.desc.equals(before.fieldTypes().get(field.name))) {
                renames.put(was, before.name() + "." + field.name);
                field.owner = before.name();
                return true;
            }
            // A constant that moved: EntityType.BAT is EntityTypes.BAT now.
            for (Index.Shape s : constants.getOrDefault(field.name, List.of())) {
                if (s.name().startsWith("net/") && s.fieldTypes().get(field.name).equals(field.desc)
                        && Changes.alike(Shims.simple(s.name()), Shims.simple(field.owner)) > 0.6) {
                    renames.put(was, s.name() + "." + field.name);
                    field.owner = s.name();
                    return true;
                }
            }
            // One of the game's blocks, items...: by its name in the registry.
            String[] named = shims.fixed("byName_" + Shims.simple(field.owner), "(Ljava/lang/String;)V");
            if (named != null) {
                MethodInsnNode call = new MethodInsnNode(Opcodes.INVOKESTATIC, named[0], named[1], named[2], false);
                code.set(field, call);
                code.insertBefore(call, new LdcInsnNode(field.name.toLowerCase(java.util.Locale.ROOT)));
                fit(code, call, Shims.returned(named), Type.getType(field.desc));
                renames.put(was, named[0] + "." + named[1]);
                return true;
            }
        }
        lost("field " + was + " " + field.desc);
        return false;
    }

    /** A method reference (Foo::bar). */
    private Handle handle(Handle handle) {
        if (handle.getTag() < Opcodes.H_INVOKEVIRTUAL || !games(handle.getOwner()) || now.get(handle.getOwner()) == null) {
            return handle;
        }
        boolean itf = now.get(handle.getOwner()).isInterface();
        String found = now.methodOwner(handle.getOwner(), handle.getName() + handle.getDesc());
        if (found != null && !(handle.getTag() == Opcodes.H_NEWINVOKESPECIAL && !found.equals(handle.getOwner()))) {
            int tag = handle.getTag() == Opcodes.H_INVOKEVIRTUAL && itf ? Opcodes.H_INVOKEINTERFACE
                    : handle.getTag() == Opcodes.H_INVOKEINTERFACE && !itf ? Opcodes.H_INVOKEVIRTUAL : handle.getTag();
            return itf == handle.isInterface() && tag == handle.getTag() ? handle
                    : new Handle(tag, handle.getOwner(), handle.getName(), handle.getDesc(), itf);
        }
        String was = handle.getOwner() + "." + handle.getName() + handle.getDesc();
        if (handle.getTag() == Opcodes.H_NEWINVOKESPECIAL) {
            String[] shim = shims.fixed("new_" + Shims.simple(handle.getOwner()), handle.getDesc());
            if (shim != null) {
                return new Handle(Opcodes.H_INVOKESTATIC, shim[0], shim[1], shim[2], false);
            }
            lost("constructor reference " + was);
            return handle;
        }
        To to = resolve(handle.getTag() == Opcodes.H_INVOKESTATIC ? Opcodes.INVOKESTATIC : Opcodes.INVOKEVIRTUAL,
                handle.getOwner(), handle.getName(), handle.getDesc());
        if (to == null) {
            lost("reference " + was);
            return handle;
        }
        renames.put(was, to.owner + "." + to.name + to.desc);
        boolean toItf = now.get(to.owner).isInterface();
        return new Handle(to.opcode == Opcodes.INVOKESTATIC ? Opcodes.H_INVOKESTATIC : toItf ? Opcodes.H_INVOKEINTERFACE : Opcodes.H_INVOKEVIRTUAL,
                to.owner, to.name, to.desc, toItf);
    }

    /** A mod's version of a game method that has another name now takes that name too. */
    private void overrides(ClassNode node) {
        if (node.name.contains("mixin")) {
            return;
        }
        for (MethodNode method : List.copyOf(node.methods)) {
            if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != 0 || method.name.startsWith("<") || method.name.contains("$")) {
                continue;
            }
            String sealed = overridden(now, node.name, method.name, method.desc, false);
            if (sealed != null && now.get(sealed).isInterface()) {
                method.access = method.access & ~Opcodes.ACC_PROTECTED | Opcodes.ACC_PUBLIC; // its class is an interface now
            }
            if (sealed != null && (now.get(sealed).methods().get(method.name + method.desc) & Opcodes.ACC_FINAL) != 0) {
                // The game lets nobody override it any more: the mod's version stays, out of the way.
                lost("override of a final method " + sealed + "." + method.name + method.desc);
                method.name += "$copperbrew";
                continue;
            }
            String oldOwner = overridden(changes.old, was(node.name), method.name, method.desc, true);
            if (oldOwner == null || sealed != null) {
                continue;
            }
            String newOwner = changes.classes.getOrDefault(oldOwner, oldOwner);
            String renamed = now.get(newOwner) == null ? null : changes.renamed(oldOwner, newOwner, method.name, method.desc);
            if (renamed != null && node.methods.stream().noneMatch(m -> m.name.equals(renamed) && m.desc.equals(method.desc))) {
                renames.put("override " + newOwner + "." + method.name + method.desc, renamed);
                method.name = renamed;
                continue;
            }
            MethodNode passing = method.desc.startsWith("()L") && now.isA(Type.getReturnType(method.desc).getInternalName(), OLD_TYPE) ? codec(node, method) : passing(node, method);
            if (passing != null) {
                renames.put("override " + newOwner + "." + method.name + method.desc, passing.desc);
                adapters.add(passing);
            } else {
                lost("override " + newOwner + "." + method.name + method.desc);
            }
        }
    }

    /** What said its type now says the type's codec. */
    private static MethodNode codec(ClassNode node, MethodNode type) {
        String desc = "()Lcom/mojang/serialization/MapCodec;";
        MethodNode m = new MethodNode(Opcodes.ACC_PUBLIC, "codec", desc, null, null);
        m.visitVarInsn(Opcodes.ALOAD, 0);
        m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, node.name, type.name, type.desc, false);
        m.visitMethodInsn(Opcodes.INVOKESTATIC, OLD_TYPE, "codecOf", "(L" + OLD_TYPE + ";)Lcom/mojang/serialization/MapCodec;", true);
        m.visitInsn(Opcodes.ARETURN);
        m.visitMaxs(0, 0);
        return node.methods.stream().anyMatch(o -> o.name.equals("codec") && o.desc.equals(desc)) ? null : m;
    }

    /** The class above {@code owner} that declares the method, the mod's own left out. */
    private String overridden(Index index, String owner, String name, String desc, boolean oldNamesUsed) {
        for (String c : index.lineage(owner)) {
            Index.Shape shape = c.equals(owner) ? null : index.get(c);
            if (shape == null || !games(c) && !c.startsWith("java/")) {
                continue;
            }
            for (String m : shape.methods().keySet()) {
                if (m.startsWith(name + "(") && (oldNamesUsed ? changes.remapper.mapMethodDesc(m.substring(name.length())) : m.substring(name.length())).equals(desc)
                        && (shape.methods().get(m) & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) == 0) {
                    return c;
                }
            }
        }
        return null;
    }
}
