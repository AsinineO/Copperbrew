package dev.copperbrew.fabric;

import com.llamalad7.mixinextras.utils.ClassGenUtils;
import dev.copperbrew.fabric.mixin.CopperbrewMixinService;
import dev.copperbrew.fabric.mixin.MixinLog;
import java.io.File;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.Remapper;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;

/** How the front end uses the {@link ClassCache}: filling it on a first start, reading it after. */
final class PatchCache {
    private PatchCache() {}

    /** The package MixinExtras defines its generated classes in, through a class of its own there. */
    private static final String EXTRAS_DUMMY = "com.llamalad7.mixinextras.sugar.impl.ref.generated.GeneratedImplDummy";

    /** The cache for this start, or {@code null} when {@code copperbrew.fabric.cache} is {@code false}. */
    static ClassCache open(CopperbrewLoader loader) throws IOException {
        if ("false".equals(System.getProperty("copperbrew.fabric.cache"))) {
            return null;
        }
        List<String> inputs = new ArrayList<>();
        inputs.add("copperbrew-class-cache 1");
        inputs.add(String.valueOf(loader.getEnvironmentType()));
        for (String property : new String[] {"java.class.path", "copperbrew.fabric.classpath"}) {
            for (String entry : System.getProperty(property, "").split(File.pathSeparator)) {
                if (!entry.isBlank()) {
                    inputs.add(entry);
                }
            }
        }
        String mods = System.getProperty("copperbrew.fabric.mods");
        if (mods != null) {
            inputs.addAll(Files.readAllLines(Paths.get(mods)));
        }
        return ClassCache.open(loader.getGameDir().resolve(".copperbrew").resolve("class-cache"), inputs);
    }

    /**
     * After a first start's entrypoints: patches every class a mixin targets that has not loaded
     * yet, saves MixinExtras' generated classes, and marks the cache whole if all of it worked.
     * Returns what it did, for the report.
     */
    static String finishFirstStart(ClassCache cache) {
        int problemsBefore = MixinLog.problems().size();
        IMixinTransformer transformer = CopperbrewMixinService.transformer();
        MixinEnvironment environment = MixinEnvironment.getCurrentEnvironment();
        transformer.audit(environment);
        int generated = generateReferenced(cache, transformer, environment);
        int extras = 0;
        for (Map.Entry<String, byte[]> e : ClassGenUtils.getDefinitions().entrySet()) {
            cache.putExtra(e.getKey().replace('.', '/'), e.getValue());
            extras++;
        }
        int problems = MixinLog.problems().size() - problemsBefore;
        if (problems > 0) {
            return "class cache not saved: Mixin reported " + problems + " problems while patching the rest";
        }
        cache.finish();
        return "class cache saved (" + cache.classNames().size() + " classes, " + generated
                + " of them made by Mixin, " + extras + " MixinExtras classes) in " + cache.root();
    }

    /**
     * Mixin makes some classes only when they are first loaded: copies of classes nested in mixins,
     * renamed into their target's package. A start from the cache never runs Mixin, so each class
     * a saved class names that exists nowhere else is made now and saved, until none is left.
     */
    private static int generateReferenced(ClassCache cache, IMixinTransformer transformer,
            MixinEnvironment environment) {
        ClassLoader game = Thread.currentThread().getContextClassLoader();
        Set<String> seen = new HashSet<>(cache.classNames());
        Deque<String> toScan = new ArrayDeque<>(seen);
        int generated = 0;
        while (!toScan.isEmpty()) {
            byte[] bytes = cache.get(toScan.pop());
            if (bytes == null) {
                continue;
            }
            for (String ref : references(bytes)) {
                if (ref.startsWith("[") || !seen.add(ref) || game.getResource(ref + ".class") != null) {
                    continue;
                }
                byte[] made = transformer.generateClass(environment, ref.replace('/', '.'));
                if (made != null) {
                    cache.put(ref, made);
                    toScan.add(ref);
                    generated++;
                }
            }
        }
        return generated;
    }

    /** Every class name a class file mentions. */
    private static Set<String> references(byte[] bytes) {
        Set<String> out = new HashSet<>();
        Remapper collect = new Remapper(Opcodes.ASM9) {
            @Override
            public String map(String internalName) {
                out.add(internalName);
                return internalName;
            }
        };
        new ClassReader(bytes).accept(new ClassRemapper(new ClassWriter(0), collect), 0);
        return out;
    }

    /** On a start from the cache: defines MixinExtras' saved classes again, before any game class. */
    static int restoreExtras(ClassCache cache) throws ReflectiveOperationException, IOException {
        MethodHandles.Lookup lookup = null;
        String dummyPackage = EXTRAS_DUMMY.substring(0, EXTRAS_DUMMY.lastIndexOf('.')).replace('.', '/');
        int n = 0;
        for (Path file : cache.extras()) {
            String name = cache.extraName(file);
            if (!name.startsWith(dummyPackage + "/") || name.indexOf('/', dummyPackage.length() + 1) >= 0) {
                throw new IllegalStateException("MixinExtras class " + name + " is outside " + dummyPackage);
            }
            if (lookup == null) {
                lookup = MethodHandles.privateLookupIn(Class.forName(EXTRAS_DUMMY), MethodHandles.lookup());
            }
            lookup.defineClass(Files.readAllBytes(file));
            n++;
        }
        return n;
    }
}
