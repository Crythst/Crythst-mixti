package io.mikaple.mixti.shadow.loaded;

import io.mikaple.mixti.MixtiException;
import io.mikaple.mixti.internal.AsmUtil;
import io.mikaple.mixti.internal.HelperGenerator;
import io.mikaple.mixti.internal.MixinDefinition;
import io.mikaple.mixti.internal.MixinPlan;
import io.mikaple.mixti.internal.TargetTransformer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Generates a standalone T$$Mixti extends T class using the reused TargetTransformer.SchemaOps merger. */
final class ShadowSchemaGenerator implements Opcodes {
    record Result(byte[] bytes, String internalName, Set<String> constructorDescs) {
    }

    private ShadowSchemaGenerator() {
    }

    static Result generate(String targetInternalName, byte[] targetClassBytes, List<MixinPlan> plans,
                           ClassLoader loader) {
        ClassNode target = new ClassNode();
        new ClassReader(targetClassBytes).accept(target, 0);
        String shadowInternal = targetInternalName + "$$Mixti";
        ClassNode shadow = new ClassNode();
        shadow.version = target.version;
        shadow.access = ACC_PUBLIC | ACC_SUPER;
        shadow.name = shadowInternal;
        shadow.superName = targetInternalName;

        Set<String> constructorDescs = new LinkedHashSet<>();
        for (MethodNode ctor : target.methods) {
            if (!ctor.name.equals("<init>")) {
                continue;
            }
            if ((ctor.access & ACC_PRIVATE) != 0) {
                continue;
            }
            if (constructorDescs.add(ctor.desc)) {
                int access = ctor.access & (ACC_PUBLIC | ACC_PROTECTED | ACC_VARARGS);
                String[] exceptions = ctor.exceptions == null ? null
                        : ctor.exceptions.toArray(new String[0]);
                MethodNode forwarding = new MethodNode(access, "<init>", ctor.desc, null, exceptions);
                InsnList code = forwarding.instructions;
                code.add(new VarInsnNode(ALOAD, 0));
                Type[] args = Type.getArgumentTypes(ctor.desc);
                int slot = 1;
                for (Type arg : args) {
                    AsmUtil.load(code, arg, slot);
                    slot += arg.getSize();
                }
                code.add(new MethodInsnNode(INVOKESPECIAL, targetInternalName, "<init>", ctor.desc, false));
                code.add(new InsnNode(RETURN));
                shadow.methods.add(forwarding);
            }
        }
        if (shadow.methods.isEmpty()) {
            throw new MixtiException("Target " + targetInternalName.replace('/', '.')
                    + " has no non-private constructor; cannot generate klass-swap shadow class");
        }

        List<MixinPlan> ordered = new ArrayList<>(plans);
        ordered.sort(Comparator.comparingInt(MixinPlan::priority)
                .thenComparingLong(MixinPlan::sequence));
        TargetTransformer.SchemaOps schema = new TargetTransformer.SchemaOps();
        for (MixinPlan plan : ordered) {
            schema.addFromMixin(plan.definition(), plan, targetInternalName);
        }
        Type selfType = HelperGenerator.helperSelfType(targetInternalName, loader);
        schema.applyToShadow(shadow, Type.getObjectType(targetInternalName), target, selfType);

        ClassWriter cw = new AsmUtil.SafeClassWriter(loader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        shadow.accept(cw);
        return new Result(cw.toByteArray(), shadowInternal, constructorDescs);
    }
}
