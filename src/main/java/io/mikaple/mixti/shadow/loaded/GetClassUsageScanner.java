package io.mikaple.mixti.shadow.loaded;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;

/** Non-fixing bytecode detector for getClass() == T.class style comparisons. */
final class GetClassUsageScanner {
    record Warning(String className, String methodName, String message) {
    }

    private GetClassUsageScanner() {
    }

    static List<Warning> scanLoaded(Instrumentation inst, Class<?> targetClass, boolean log) {
        List<Warning> warnings = new ArrayList<>();
        String targetInternal = targetClass.getName().replace('.', '/');
        Type targetType = Type.getObjectType(targetInternal);
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c == null || c.isArray() || c.isPrimitive()) continue;
            String name = c.getName();
            if (name.startsWith("java.") || name.startsWith("javax.")
                    || name.startsWith("jdk.") || name.startsWith("sun.")
                    || name.startsWith("com.sun.")) {
                continue;
            }
            byte[] bytes = LoadedClassBytes.read(c);
            if (bytes == null || !NewPointRewriter.referencesName(bytes, targetInternal)) continue;
            ClassNode node = new ClassNode();
            try {
                new ClassReader(bytes).accept(node, 0);
            } catch (RuntimeException e) {
                continue;
            }
            for (MethodNode method : node.methods) {
                if (method.instructions == null) continue;
                List<AbstractInsnNode> insns = new ArrayList<>();
                for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn.getOpcode() >= 0) insns.add(insn);
                }
                for (int i = 0; i < insns.size(); i++) {
                    AbstractInsnNode insn = insns.get(i);
                    if (!(insn instanceof JumpInsnNode jump)) continue;
                    if (jump.getOpcode() != Opcodes.IF_ACMPEQ && jump.getOpcode() != Opcodes.IF_ACMPNE) continue;
                    boolean hasGetClass = false;
                    boolean hasTargetClass = false;
                    for (int j = Math.max(0, i - 4); j < i; j++) {
                        AbstractInsnNode prev = insns.get(j);
                        if (prev instanceof MethodInsnNode m && m.getOpcode() == Opcodes.INVOKEVIRTUAL
                                && m.owner.equals("java/lang/Object") && m.name.equals("getClass")
                                && m.desc.equals("()Ljava/lang/Class;")) {
                            hasGetClass = true;
                        }
                        if (prev instanceof LdcInsnNode ldc && ldc.cst instanceof Type t && t.equals(targetType)) {
                            hasTargetClass = true;
                        }
                    }
                    if (hasGetClass && hasTargetClass) {
                        String msg = "[Mixti][loaded-schema] WARN getClass()==Target.class comparison in "
                                + node.name.replace('/', '.') + "." + method.name + method.desc;
                        Warning warning = new Warning(node.name.replace('/', '.'), method.name, msg);
                        warnings.add(warning);
                        if (log) {
                            System.err.println(msg);
                        }
                        break;
                    }
                }
            }
        }
        return warnings;
    }
}
