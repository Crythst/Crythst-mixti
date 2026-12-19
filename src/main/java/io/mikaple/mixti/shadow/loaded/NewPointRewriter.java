package io.mikaple.mixti.shadow.loaded;

import io.mikaple.mixti.internal.AsmUtil;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;

import java.nio.charset.StandardCharsets;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Rewrites NEW T + INVOKESPECIAL T.<init> to the concrete T$$Mixti constructor. */
final class NewPointRewriter {
    record Result(byte[] bytes, boolean changed, int rewrittenSites) {
    }

    private static final class NewValue extends BasicValue {
        final TypeInsnNode newInsn;

        NewValue(Type type, TypeInsnNode newInsn) {
            super(type);
            this.newInsn = newInsn;
        }
    }

    private static final class TrackingInterpreter extends BasicInterpreter {
        private final Set<String> targets;
        private final Map<MethodInsnNode, TypeInsnNode> pairs;

        TrackingInterpreter(Set<String> targets, Map<MethodInsnNode, TypeInsnNode> pairs) {
            super(Opcodes.ASM9);
            this.targets = targets;
            this.pairs = pairs;
        }

        @Override
        public BasicValue newOperation(AbstractInsnNode insn) throws AnalyzerException {
            if (insn.getOpcode() == Opcodes.NEW && insn instanceof TypeInsnNode typeInsn
                    && targets.contains(typeInsn.desc)) {
                return new NewValue(Type.getObjectType(typeInsn.desc), typeInsn);
            }
            return super.newOperation(insn);
        }

        @Override
        public BasicValue copyOperation(AbstractInsnNode insn, BasicValue value) throws AnalyzerException {
            return value;
        }

        @Override
        public BasicValue naryOperation(AbstractInsnNode insn, List<? extends BasicValue> values)
                throws AnalyzerException {
            if (insn instanceof MethodInsnNode method && method.getOpcode() == Opcodes.INVOKESPECIAL
                    && method.name.equals("<init>") && targets.contains(method.owner) && !values.isEmpty()) {
                BasicValue receiver = values.get(0);
                if (receiver instanceof NewValue nv) {
                    pairs.putIfAbsent(method, nv.newInsn);
                }
            }
            return super.naryOperation(insn, values);
        }
    }

    private NewPointRewriter() {
    }

    static boolean referencesName(byte[] classBytes, String internalName) {
        if (classBytes == null || internalName == null) return false;
        byte[] needle = internalName.getBytes(StandardCharsets.UTF_8);
        outer:
        for (int i = 0; i + needle.length <= classBytes.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (classBytes[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    static Result rewrite(byte[] classBytes, String ownerInternalName,
                          Map<String, String> targetToShadow,
                          Map<String, Set<String>> targetCtorDescs,
                          ClassLoader loader) {
        if (classBytes == null || targetToShadow.isEmpty()) {
            return new Result(classBytes, false, 0);
        }
        boolean touch = false;
        for (String target : targetToShadow.keySet()) {
            if (referencesName(classBytes, target)) {
                touch = true;
                break;
            }
        }
        if (!touch) {
            return new Result(classBytes, false, 0);
        }
        ClassNode node = new ClassNode();
        new ClassReader(classBytes).accept(node, 0);
        int rewritten = 0;
        Set<String> targets = targetToShadow.keySet();
        for (MethodNode method : node.methods) {
            if (method.instructions == null || method.instructions.size() == 0) continue;
            if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) continue;
            Map<MethodInsnNode, TypeInsnNode> pairs = new IdentityHashMap<>();
            TrackingInterpreter interpreter = new TrackingInterpreter(targets, pairs);
            try {
                new Analyzer<>(interpreter).analyze(node.name, method);
            } catch (AnalyzerException | RuntimeException e) {
                // Leave this method untouched (a missed new point is safe and can be batch-swapped later).
                continue;
            }
            for (Map.Entry<MethodInsnNode, TypeInsnNode> entry : pairs.entrySet()) {
                MethodInsnNode init = entry.getKey();
                TypeInsnNode newInsn = entry.getValue();
                String shadow = targetToShadow.get(init.owner);
                if (shadow == null || newInsn == null || !newInsn.desc.equals(init.owner)) continue;
                Set<String> ctors = targetCtorDescs.get(init.owner);
                if (ctors == null || !ctors.contains(init.desc)) continue;
                newInsn.desc = shadow;
                init.owner = shadow;
                rewritten++;
            }
        }
        if (rewritten == 0) {
            return new Result(classBytes, false, 0);
        }
        ClassWriter cw = new AsmUtil.SafeClassWriter(loader,
                ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        node.accept(cw);
        return new Result(cw.toByteArray(), true, rewritten);
    }
}
