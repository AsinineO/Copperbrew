package dev.copperbrew.old;

import cpw.mods.modlauncher.Launcher;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.extensibility.IMixinErrorHandler;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.transformer.Config;

/**
 * One mod's patch (mixin) that finds nothing to change, or that clashes with another mod's or the loader's, is
 * left out with a line in the log: Java's Minecraft would stop there, and all this engine's mods with it. The
 * class it failed on is made again from the start, for the patch may have changed half of it by then.
 */
public final class Patches implements IMixinErrorHandler {
    private static final Pattern NAMED = Pattern.compile("(\\S+?\\.json):(\\S+?) from mod ");
    private static volatile String failed;

    /** Before the game's classes load. */
    static void mayMiss() {
        try {
            Mixins.registerErrorHandlerClass(Patches.class.getName());
            for (Config each : Mixins.getConfigs()) {
                needNotFind(each.getConfig());
            }
            for (Object config : configs()) {
                needNotFind(config);
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> plugins = (Map<String, Object>) read(read(Launcher.INSTANCE, "launchPlugins"), "plugins");
            Object mixin = plugins.get("mixin");
            Class<?> kind = Class.forName("cpw.mods.modlauncher.serviceapi.ILaunchPluginService");
            plugins.put("mixin", Proxy.newProxyInstance(kind.getClassLoader(), new Class<?>[] {kind}, (self, method, args) -> {
                ClassNode node = null;
                if (args != null && method.getName().startsWith("processClass")) {
                    for (Object arg : args) {
                        node = arg instanceof ClassNode ? (ClassNode) arg : node;
                    }
                }
                ClassNode before = node == null || patchesOf(node.name) == 0 ? null : new ClassNode();
                if (before != null) {
                    node.accept(before);
                }
                while (true) {
                    try {
                        Object done = method.invoke(mixin, args);
                        if (node != null && done != null && (remembersHeights(node) | oneAtATime(node))) {
                            done = done instanceof Integer ? (Object) ((Integer) done | 0x100) : (Object) true; // written again
                        }
                        return node != null && HELPER && drawsNothing(node) ? (method.getReturnType() == boolean.class ? (Object) true : done) : done;
                    } catch (InvocationTargetException e) {
                        if (before == null || !leftOut(node.name, e.getCause())) {
                            throw e.getCause();
                        }
                        ClassNode again = new ClassNode();
                        before.accept(again);
                        for (Field field : ClassNode.class.getFields()) {
                            if (!Modifier.isStatic(field.getModifiers())) {
                                field.set(node, field.get(again));
                            }
                        }
                    }
                }
            }));
        } catch (ReflectiveOperationException e) {
            System.err.println("Copperbrew: a mod's patch that fails stops the others: " + e);
        }
    }

    /**
     * The noise generators work the noise at four corners out for each height they are asked for, and mods' features
     * ask for whole areas, again and again: {@link Heights} remembers the heights, and the corners that heights share.
     */
    private static boolean remembersHeights(ClassNode node) {
        if (!node.name.startsWith("net/minecraft/") || !node.name.matches(".*/(NoiseChunkGenerator|NoiseBasedChunkGenerator)")) {
            return false;
        }
        boolean found = false;
        for (MethodNode method : new java.util.ArrayList<>(node.methods)) {
            boolean corner = method.desc.equals("(II)[D");
            if (!corner && !method.desc.matches("\\(IIL[\\w/]*Heightmap\\$Types?;(L[\\w/]+;)*\\)I") || (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0) {
                continue;
            }
            int args = org.objectweb.asm.Type.getArgumentTypes(method.desc).length;
            MethodNode asked = new MethodNode(method.access, method.name, method.desc, method.signature, null);
            method.name += "$worked_out";
            method.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL;
            LabelNode unknown = new LabelNode();
            InsnList code = asked.instructions;
            for (int i = 0; i <= args; i++) {
                code.add(new VarInsnNode(i == 1 || i == 2 ? Opcodes.ILOAD : Opcodes.ALOAD, i));
            }
            code.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL, node.name, method.name, method.desc, false));
            // Asked before: the answer is there, and the call above is jumped over.
            InsnList first = new InsnList();
            key(first, args);
            first.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, HEIGHTS, "known", KEY + "Z", false));
            first.add(new JumpInsnNode(Opcodes.IFEQ, unknown));
            first.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, HEIGHTS, corner ? "corner" : "height", corner ? "()[D" : "()I", false));
            first.add(new InsnNode(corner ? Opcodes.ARETURN : Opcodes.IRETURN));
            first.add(unknown);
            first.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            code.insert(first);
            key(code, args);
            code.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, HEIGHTS, "keep", (corner ? "([D" : "(I") + KEY.substring(1) + (corner ? "[D" : "I"), false));
            code.add(new InsnNode(corner ? Opcodes.ARETURN : Opcodes.IRETURN));
            asked.maxLocals = args + 1;
            asked.maxStack = Math.max(6, args + 1);
            node.methods.add(asked);
            found = true;
        }
        return found;
    }

    /**
     * The game's lists that mods add to while they load (an item's looks, a dispenser's ways) are plain maps, and mods load
     * beside the main thread: two adding at once broke the loader's state, and with it every mod's setup. One waits for the other now.
     */
    private static boolean oneAtATime(ClassNode node) {
        if (!node.name.startsWith("net/minecraft/")) {
            return false;
        }
        boolean found = false;
        for (MethodNode method : node.methods) {
            int kind = method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_SYNCHRONIZED);
            if (kind != Opcodes.ACC_STATIC || !method.desc.endsWith(")V") || method.desc.startsWith("()") || method.name.startsWith("lambda$")) {
                continue;
            }
            boolean shared = false;
            boolean adds = false;
            for (org.objectweb.asm.tree.AbstractInsnNode one = method.instructions.getFirst(); one != null; one = one.getNext()) {
                if (one.getOpcode() == Opcodes.GETSTATIC) {
                    shared |= ((org.objectweb.asm.tree.FieldInsnNode) one).desc.equals("Ljava/util/Map;");
                } else if (one instanceof org.objectweb.asm.tree.MethodInsnNode) {
                    String called = ((org.objectweb.asm.tree.MethodInsnNode) one).name;
                    adds |= called.equals("put") || called.equals("putIfAbsent") || called.equals("computeIfAbsent");
                }
            }
            if (shared && adds) {
                method.access |= Opcodes.ACC_SYNCHRONIZED;
                found = true;
            }
        }
        if (found) {
            System.err.println("Copperbrew: added to one at a time: " + node.name);
        }
        return found;
    }

    private static final String HEIGHTS = "dev/copperbrew/old/Heights";
    private static final String KEY = "(Ljava/lang/Object;IILjava/lang/Object;Ljava/lang/Object;)";

    /** The generator, the column, the kind of height and the world's random state, where this version hands one. */
    private static void key(InsnList code, int args) {
        code.add(new VarInsnNode(Opcodes.ALOAD, 0));
        code.add(new VarInsnNode(Opcodes.ILOAD, 1));
        code.add(new VarInsnNode(Opcodes.ILOAD, 2));
        code.add(args > 2 ? new VarInsnNode(Opcodes.ALOAD, 3) : new InsnNode(Opcodes.ACONST_NULL));
        code.add(args > 3 ? new VarInsnNode(Opcodes.ALOAD, args) : new InsnNode(Opcodes.ACONST_NULL));
    }

    /** A process that only makes land: see {@code own_folder} and the helpers in horizon-bridge. */
    private static final boolean HELPER = Boolean.getBoolean("copperbrew.bridge.helper");
    /** What loads the pictures, models and sounds, by the names of 1.20 and later, then 1.16.5's. */
    private static final List<String> DRAWING = java.util.Arrays.asList(
            "resources/model/ModelManager", "sounds/SoundManager", "particle/ParticleEngine", "resources/PaintingTextureManager",
            "resources/MobEffectTextureManager", "renderer/block/BlockRenderDispatcher", "renderer/entity/ItemRenderer",
            "renderer/model/ModelManager", "audio/SoundHandler", "particle/ParticleManager", "renderer/texture/PaintingSpriteUploader",
            "renderer/texture/PotionSpriteUploader", "renderer/BlockRendererDispatcher", "renderer/ItemRenderer");

    /** The game's resource manager takes no listener that loads {@link #DRAWING}; whether this was its class. */
    private static boolean drawsNothing(ClassNode node) {
        if (!node.name.endsWith("ReloadableResourceManager") || (node.access & Opcodes.ACC_INTERFACE) != 0) {
            return false;
        }
        boolean found = false;
        for (MethodNode method : node.methods) {
            if (!method.desc.matches("\\(Lnet/minecraft/[\\w/]*ReloadListener;\\)V") || (method.access & Opcodes.ACC_STATIC) != 0) {
                continue;
            }
            InsnList first = new InsnList();
            for (String each : DRAWING) {
                String name = "net/minecraft/client/" + each;
                if (Thread.currentThread().getContextClassLoader().getResource(name + ".class") == null) {
                    continue; // another version's
                }
                LabelNode next = new LabelNode();
                first.add(new VarInsnNode(Opcodes.ALOAD, 1));
                first.add(new TypeInsnNode(Opcodes.INSTANCEOF, name));
                first.add(new JumpInsnNode(Opcodes.IFEQ, next));
                first.add(new InsnNode(Opcodes.RETURN));
                first.add(next);
                first.add(new org.objectweb.asm.tree.FrameNode(Opcodes.F_SAME, 0, null, 0, null));
            }
            method.instructions.insert(first);
            found = true;
        }
        System.err.println("Copperbrew: a helper " + (found ? "loads no pictures, models and sounds" : "loads all the game draws with"));
        return found;
    }

    /** A patch no longer must find its place, unless it says so itself. */
    private static void needNotFind(Object config) throws ReflectiveOperationException {
        Object options = read(config, "injectorOptions");
        Field needed = options.getClass().getDeclaredField("defaultRequireValue");
        needed.setAccessible(true);
        needed.setInt(options, 0);
    }

    /** Fabric Loader's versions from which it gave mods each of these levels of its Mixin (newest first). */
    private static final Object[][] LEVELS = {{"0.19.4", 17004}, {"0.19.0", 17001}, {"0.18.4", 17000}, {"0.17.3", 16005}, {"0.16.0", 14000}};

    /**
     * Fabric's Mixin treats each mod as the Fabric Loader it asks for did, and Connector tells it of levels up to
     * 0.10 only: a mod's additions to Minecraft's enums need the level the mod asked for. Before any game class loads.
     */
    static void levels() {
        Pattern wanted = Pattern.compile("\"fabric-?loader\"\\s*:\\s*\\[?\\s*\"[^\"0-9]*([0-9.]+)");
        for (Config each : Mixins.getConfigs()) {
            IMixinConfig config = each.getConfig();
            try {
                if (!config.hasDecoration("fabric-compat") || !config.hasDecoration("fabric-modId")) {
                    continue; // not a Fabric mod's
                }
                Object loader = Class.forName("net.fabricmc.loader.api.FabricLoader", true, Thread.currentThread().getContextClassLoader())
                        .getMethod("getInstance").invoke(null);
                Object mod = call(loader, "getModContainer", config.<Object>getDecoration("fabric-modId"));
                // Connector's own list of what mods need is empty this early.
                Object about = call(call(mod, "orElseThrow"), "findPath", "fabric.mod.json");
                Matcher needs = wanted.matcher(java.nio.file.Files.readString((java.nio.file.Path) call(about, "orElseThrow")));
                String asked = needs.find() ? needs.group(1) : "0";
                for (Object[] level : LEVELS) {
                    if (Runtime.Version.parse(plain(asked)).compareTo(Runtime.Version.parse(plain((String) level[0]))) >= 0) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> decorations = (Map<String, Object>) read(config, "decorations");
                        decorations.put("fabric-compat", level[1]);
                        break;
                    }
                }
            } catch (ReflectiveOperationException | java.io.IOException | RuntimeException e) {
                // A mod with no Fabric description of its own (made for Forge as well) keeps the level it has.
            }
        }
    }

    /** "0.19.4-beta" as Java's own version numbers, which start above 0: "1.19.4". */
    private static String plain(String version) {
        Matcher numbers = Pattern.compile("0\\.(\\d+)(?:\\.(\\d+))?").matcher(version);
        return !numbers.lookingAt() ? "1" : "1." + numbers.group(1) + (numbers.group(2) == null || numbers.group(2).matches("0+") ? "" : "." + numbers.group(2));
    }

    private static Object call(Object on, String name, Object... args) throws ReflectiveOperationException {
        for (Class<?> kind = on.getClass(); kind != null; kind = kind.getSuperclass()) {
            for (java.lang.reflect.Method method : kind.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == args.length && !method.isBridge()) {
                    if (kind.getModule() != Object.class.getModule()) {
                        method.setAccessible(true);
                    }
                    return method.invoke(on, args);
                }
            }
        }
        for (java.lang.reflect.Method method : on.getClass().getMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == args.length) {
                return method.invoke(on, args);
            }
        }
        throw new NoSuchMethodException(name + " in " + on.getClass().getName());
    }

    private static Collection<?> configs() throws ReflectiveOperationException {
        Object transformer = MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
        return transformer == null ? List.of() : (Collection<?>) read(read(transformer, "processor"), "configs");
    }

    private static int patchesOf(String name) throws ReflectiveOperationException {
        int count = 0;
        for (Object config : configs()) {
            List<?> those = (List<?>) ((Map<?, ?>) read(config, "mixinMapping")).get(name.replace('/', '.'));
            count += those == null ? 0 : those.size();
        }
        return count;
    }

    /** Takes the patch the error is about off the class; false where that is not known. */
    private static boolean leftOut(String name, Throwable error) throws ReflectiveOperationException {
        String which = failed;
        failed = null;
        for (Throwable each = error; which == null && each != null; each = each.getCause()) {
            Matcher named = NAMED.matcher(String.valueOf(each.getMessage()));
            which = named.find() ? named.group(1) + ":" + named.group(2) : null;
        }
        boolean found = false;
        for (Object config : which == null ? List.of() : configs()) {
            List<?> those = (List<?>) ((Map<?, ?>) read(config, "mixinMapping")).get(name.replace('/', '.'));
            String wanted = which;
            found |= those != null && those.removeIf(patch -> wanted.equals(said((IMixinInfo) patch)));
        }
        if (found) {
            Throwable cause = error;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            System.err.println("skipped patch " + which + " of " + name + ": " + cause.getMessage());
            if (!cause.getClass().getName().startsWith("org.spongepowered.")) {
                cause.printStackTrace(); // Mixin's own faults say it all in their message
            }
        }
        return found;
    }

    private static String said(IMixinInfo patch) {
        return patch.getConfig().getName() + ":" + patch.getName();
    }

    private static Object read(Object from, String name) throws ReflectiveOperationException {
        for (Class<?> kind = from.getClass(); kind != null; kind = kind.getSuperclass()) {
            for (Field field : kind.getDeclaredFields()) {
                if (field.getName().equals(name)) {
                    field.setAccessible(true);
                    return field.get(from);
                }
            }
        }
        throw new NoSuchFieldException(name + " in " + from.getClass().getName());
    }

    @Override
    public ErrorAction onPrepareError(IMixinConfig config, Throwable error, IMixinInfo mixin, ErrorAction action) {
        System.err.println("skipped patch " + said(mixin) + ": " + error.getMessage());
        return ErrorAction.NONE;
    }

    @Override
    public ErrorAction onApplyError(String target, Throwable error, IMixinInfo mixin, ErrorAction action) {
        failed = said(mixin);
        return ErrorAction.ERROR;
    }
}
