package dev.copperbrew.fabric.mixin;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.launch.platform.container.ContainerHandleVirtual;
import org.spongepowered.asm.launch.platform.container.IContainerHandle;
import org.spongepowered.asm.logging.ILogger;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.mixin.transformer.IMixinTransformerFactory;
import org.spongepowered.asm.service.IAdviceProvider;
import org.spongepowered.asm.service.IClassBytecodeProvider;
import org.spongepowered.asm.service.IFeatureValidator;
import org.spongepowered.asm.service.IClassProvider;
import org.spongepowered.asm.service.IClassTracker;
import org.spongepowered.asm.service.IMixinAuditTrail;
import org.spongepowered.asm.service.IMixinInternal;
import org.spongepowered.asm.service.ITransformer;
import org.spongepowered.asm.service.ITransformerProvider;
import org.spongepowered.asm.service.MixinServiceAbstract;

/**
 * Copperbrew as a host for the Mixin library, in the role Fabric Loader's Knot class loader plays:
 * Mixin reads classes through it and the front end's game class loader passes every class it
 * defines through Mixin's transformer. Written for Copperbrew from Mixin's service interfaces.
 */
public final class CopperbrewMixinService extends MixinServiceAbstract
        implements IClassProvider, IClassBytecodeProvider, ITransformerProvider, IClassTracker {
    /** The game's class loader and how to ask it whether a class is already defined. */
    private static volatile URLClassLoader game;
    private static volatile Predicate<String> loaded = name -> false;

    private static final Set<String> INVALID = ConcurrentHashMap.newKeySet();
    private static volatile IMixinTransformerFactory factory;
    private static volatile IMixinTransformer transformer;

    public CopperbrewMixinService() {}

    /** Called by the front end before Mixin starts. */
    public static void connect(URLClassLoader gameLoader, Predicate<String> isLoaded,
            java.util.function.BiFunction<String, byte[], byte[]> beforeMixin) {
        game = gameLoader;
        loaded = isLoaded;
        preMixinFn = beforeMixin;
    }

    private static volatile java.util.function.BiFunction<String, byte[], byte[]> preMixinFn = (n, b) -> b;

    /** Mixin's transformer, once Mixin has started. */
    public static synchronized IMixinTransformer transformer() {
        if (transformer == null) {
            if (factory == null) {
                throw new IllegalStateException("Mixin has not offered a transformer factory");
            }
            transformer = factory.createTransformer();
        }
        return transformer;
    }

    /** Whether a class was named invalid by Mixin (a mixin class, which must never load as itself). */
    public static boolean isInvalid(String name) {
        return INVALID.contains(name);
    }

    // IMixinService

    @Override
    public String getName() {
        return "Copperbrew";
    }

    @Override
    public boolean isValid() {
        return game != null;
    }

    @Override
    public void offer(IMixinInternal internal) {
        if (internal instanceof IMixinTransformerFactory f) {
            factory = f;
        }
        super.offer(internal);
    }

    @Override
    public MixinEnvironment.CompatibilityLevel getMaxCompatibilityLevel() {
        // Mixin's MAX_SUPPORTED is Java 13 in this version; Fabric's build handles class files up
        // to Java 25, which the mods' configs ask for.
        return MixinEnvironment.CompatibilityLevel.JAVA_25;
    }

    @Override
    public IClassProvider getClassProvider() {
        return this;
    }

    @Override
    public IClassBytecodeProvider getBytecodeProvider() {
        return this;
    }

    @Override
    public ITransformerProvider getTransformerProvider() {
        return this;
    }

    @Override
    public IClassTracker getClassTracker() {
        return this;
    }

    @Override
    public IMixinAuditTrail getAuditTrail() {
        return null;
    }

    @Override
    public IFeatureValidator getFeatureValidator() {
        return null;
    }

    @Override
    public IAdviceProvider getAdviceProvider() {
        return null;
    }

    @Override
    public Collection<String> getPlatformAgents() {
        return List.of("org.spongepowered.asm.launch.platform.MixinPlatformAgentDefault");
    }

    @Override
    public IContainerHandle getPrimaryContainer() {
        return new ContainerHandleVirtual(getName());
    }

    @Override
    public InputStream getResourceAsStream(String name) {
        return game.getResourceAsStream(name);
    }

    @Override
    protected ILogger createLogger(String name) {
        return new MixinLog(name);
    }

    // IClassProvider

    @Override
    @Deprecated
    public URL[] getClassPath() {
        return game.getURLs();
    }

    @Override
    public Class<?> findClass(String name) throws ClassNotFoundException {
        return Class.forName(name, true, game);
    }

    @Override
    public Class<?> findClass(String name, boolean initialize) throws ClassNotFoundException {
        return Class.forName(name, initialize, game);
    }

    @Override
    public Class<?> findAgentClass(String name, boolean initialize) throws ClassNotFoundException {
        return Class.forName(name, initialize, CopperbrewMixinService.class.getClassLoader());
    }

    // IClassBytecodeProvider: the class from its jar (or the JDK), before any mixin.

    @Override
    public ClassNode getClassNode(String name) throws ClassNotFoundException, IOException {
        return getClassNode(name, true, 0);
    }

    @Override
    public ClassNode getClassNode(String name, boolean runTransformers) throws ClassNotFoundException, IOException {
        return getClassNode(name, runTransformers, 0);
    }

    @Override
    public ClassNode getClassNode(String name, boolean runTransformers, int readerFlags)
            throws ClassNotFoundException, IOException {
        String path = name.replace('.', '/') + ".class";
        try (InputStream in = game.getResourceAsStream(path)) {
            if (in == null) {
                throw new ClassNotFoundException(name);
            }
            ClassNode node = new ClassNode();
            // Mixin sees the class as the game will before mixins: with access widened.
            new ClassReader(preMixinFn.apply(name, in.readAllBytes())).accept(node, readerFlags);
            return node;
        }
    }

    // ITransformerProvider: Copperbrew runs no other transformers.

    @Override
    public Collection<ITransformer> getTransformers() {
        return List.of();
    }

    @Override
    public Collection<ITransformer> getDelegatedTransformers() {
        return List.of();
    }

    @Override
    public void addTransformerExclusion(String name) {}

    // IClassTracker

    @Override
    public void registerInvalidClass(String name) {
        INVALID.add(name);
    }

    @Override
    public boolean isClassLoaded(String name) {
        return loaded.test(name);
    }

    @Override
    public String getClassRestrictions(String name) {
        return "";
    }
}
