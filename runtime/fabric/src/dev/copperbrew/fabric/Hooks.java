package dev.copperbrew.fabric;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Copperbrew's host hooks: changes to Minecraft's behaviour that Fabric mods rely on and that Fabric
 * API makes with its own patches (mixins). Copperbrew does not apply Fabric API's patches to
 * Minecraft; it provides the behaviour itself, here by rewriting the named method as its class
 * loads (with the JDK's class-file library), and later in the host. Each hook names the Fabric
 * patch whose behaviour it provides.
 */
final class Hooks {
    private Hooks() {}

    /** A change to one class's bytecode. */
    interface Hook {
        byte[] apply(byte[] classFile, ClassLoader loader);
    }

    private static final Map<String, Hook> HOOKS = Map.of(
            "net.minecraft.core.MappedRegistry", Hooks::bindValueOnRegister);

    private static final List<String> APPLIED = new CopyOnWriteArrayList<>();

    static Hook forClass(String name) {
        return HOOKS.get(name);
    }

    /** What the hooks did, for the report. */
    static List<String> applied() {
        return APPLIED;
    }

    private static final String REGISTER_TYPE =
            "(Lnet/minecraft/resources/ResourceKey;Ljava/lang/Object;Lnet/minecraft/core/RegistrationInfo;)"
                    + "Lnet/minecraft/core/Holder$Reference;";

    /**
     * {@code MappedRegistry.register(key, value, info)} binds the new holder to its value before
     * returning it, so the value can be read at once. Vanilla binds values only when the registry
     * freezes, after every mod has registered; mods (Balm, and so Waystones) read back what they
     * have just registered. Fabric API does the same in {@code MappedRegistryMixin} (an
     * {@code @Inject} at the return of {@code register}). Binding again at the freeze is harmless:
     * it sets the same value.
     */
    private static byte[] bindValueOnRegister(byte[] bytes, ClassLoader loader) {
        ClassDesc reference = ClassDesc.of("net.minecraft.core.Holder$Reference");
        MethodTypeDesc bindValue = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object);
        int[] returns = {0};
        ClassFile classFile = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(
                ClassHierarchyResolver.defaultResolver().orElse(ClassHierarchyResolver.ofResourceParsing(loader))));
        ClassModel model = classFile.parse(bytes);
        byte[] out = classFile.transformClass(model, ClassTransform.transformingMethodBodies(
                method -> method.methodName().equalsString("register")
                        && method.methodType().equalsString(REGISTER_TYPE),
                (code, element) -> {
                    if (element instanceof ReturnInstruction r && r.opcode() == Opcode.ARETURN) {
                        // The holder about to be returned: holder.bindValue(value), then return it.
                        code.dup();
                        code.aload(2);
                        code.invokevirtual(reference, "bindValue", bindValue);
                        returns[0]++;
                    }
                    code.with(element);
                }));
        if (returns[0] == 0) {
            throw new IllegalStateException("hook: MappedRegistry.register" + REGISTER_TYPE
                    + " not found; this Minecraft version needs its own hook");
        }
        APPLIED.add("MappedRegistry.register binds values as they are registered (" + returns[0] + " return)");
        return out;
    }
}
