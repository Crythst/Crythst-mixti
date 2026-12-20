package io.mikaple.mixti.internal;

import io.mikaple.mixti.MixtiException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InnerClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Generates a static-only helper class from a mixin class using ASM.
 * Instance methods become static methods with the target object at slot 0.
 */
public final class HelperGenerator implements Opcodes {
    private static final String SHADOW_SUPPORT = "io/mikaple/mixti/internal/ShadowSupport";
    private static final Type OBJECT_TYPE = Type.getObjectType("java/lang/Object");

    private HelperGenerator() {
    }

    /** Whether the target class can be named directly from a helper in another package. */
    public static boolean isTargetAccessible(ClassNode target) {
        if (target == null) return true;
        if ((target.access & ACC_PUBLIC) == 0) return false;
        if (target.innerClasses != null) {
            for (InnerClassNode inner : target.innerClasses) {
                if (target.name.equals(inner.name)) {
                    if ((inner.access & ACC_PUBLIC) == 0) return false;
                    break;
                }
            }
        }
        return true;
    }

    /**
     * The descriptor type used for the target receiver in helper methods. For
     * package-private target classes (often anonymous inner classes) the helper
     * lives in another package and cannot reference the target type directly,
     * so Object is used instead.
     */
    public static Type helperSelfType(ClassNode target) {
        return target != null && isTargetAccessible(target)
                ? Type.getObjectType(target.name) : OBJECT_TYPE;
    }

    /**
     * Computes the helper receiver type from the raw target class resource so
     * runtime access widening cannot make the helper and caller descriptors
     * disagree.
     */
    public static Type helperSelfType(String targetInternalName, ClassLoader loader) {
        if (targetInternalName == null) return OBJECT_TYPE;
        ClassLoader l = loader != null ? loader : HelperGenerator.class.getClassLoader();
        try (java.io.InputStream in = l.getResourceAsStream(targetInternalName + ".class")) {
            if (in == null) return Type.getObjectType(targetInternalName);
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return isTargetAccessible(node) ? Type.getObjectType(targetInternalName) : OBJECT_TYPE;
        } catch (java.io.IOException | RuntimeException e) {
            return Type.getObjectType(targetInternalName);
        }
    }

    private static final class GenContext {
        final String helperName;
        final String targetInternalName;
        final Type targetType;
        final Type selfType;
        final boolean targetAccessible;
        final boolean targetInterface;
        final AccessResolver resolver;

        GenContext(String helperName, String targetInternalName, Type targetType,
                   Type selfType, boolean targetAccessible, boolean targetInterface,
                   AccessResolver resolver) {
            this.helperName = helperName;
            this.targetInternalName = targetInternalName;
            this.targetType = targetType;
            this.selfType = selfType;
            this.targetAccessible = targetAccessible;
            this.targetInterface = targetInterface;
            this.resolver = resolver;
        }

        void emitTargetClass(InsnList code) {
            emitClassConstant(code, targetInternalName, targetAccessible);
        }

        void emitClassConstant(InsnList code, String ownerInternal, boolean accessible) {
            if (accessible) {
                code.add(new LdcInsnNode(Type.getObjectType(ownerInternal)));
            } else {
                code.add(new LdcInsnNode(ownerInternal));
                code.add(new LdcInsnNode(Type.getObjectType(helperName)));
                AsmUtil.invokeStatic(code, SHADOW_SUPPORT, "resolveClass",
                        "(Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Class;");
            }
        }

        Type receiverStackType(String ownerInternal) {
            if (!targetAccessible && targetInternalName.equals(ownerInternal)) {
                return OBJECT_TYPE;
            }
            return Type.getObjectType(ownerInternal);
        }
    }

    private static final class AccessResolver {
        private final ClassLoader loader;
        private final String targetInternalName;
        private final String mixinPackage;
        private final Map<String, ClassNode> classes = new HashMap<>();
        private final Set<String> missing = new HashSet<>();

        AccessResolver(ClassLoader loader, String targetInternalName, String mixinInternalName) {
            this.loader = loader != null ? loader : HelperGenerator.class.getClassLoader();
            this.targetInternalName = targetInternalName;
            int slash = mixinInternalName == null ? -1 : mixinInternalName.lastIndexOf('/');
            this.mixinPackage = slash < 0 ? "" : mixinInternalName.substring(0, slash + 1);
        }

        ClassNode read(String internalName) {
            if (internalName == null || internalName.startsWith("[")) return null;
            ClassNode cached = classes.get(internalName);
            if (cached != null) return cached;
            if (!missing.add(internalName)) return null;
            try (java.io.InputStream in = loader.getResourceAsStream(internalName + ".class")) {
                if (in == null) return null;
                ClassNode node = new ClassNode();
                new ClassReader(in).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                classes.put(internalName, node);
                return node;
            } catch (java.io.IOException | RuntimeException e) {
                return null;
            }
        }

        /**
         * Resolves a mixin superclass call ({@code super.foo()} in a mixin that extends
         * another mixin class) to the actual target superclass where the parent mixin
         * contributes its method. Calling the mixin class directly is impossible because
         * target instances do not implement the mixin's own type.
         */
        String resolveMixinSuperTarget(String owner, String targetInternalName) {
            if (owner == null || owner.equals(targetInternalName)) return owner;
            ClassNode mixin = read(owner);
            if (mixin == null) return owner;
            java.util.List<String> targets = new java.util.ArrayList<>();
            readMixinTargets(mixin, targets);
            if (targets.isEmpty()) return owner;
            ClassNode targetInfo = read(targetInternalName);
            String ancestor = targetInfo == null ? null : targetInfo.superName;
            for (int depth = 0; ancestor != null && depth < 64; depth++) {
                if (targets.contains(ancestor)) return ancestor;
                ClassNode node = read(ancestor);
                ancestor = node == null ? null : node.superName;
            }
            return owner;
        }

        private static void readMixinTargets(ClassNode mixin, java.util.List<String> out) {
            AnnotationNode ann = findAnnotation(mixin.visibleAnnotations,
                    "Lorg/spongepowered/asm/mixin/Mixin;");
            if (ann == null) {
                ann = findAnnotation(mixin.invisibleAnnotations,
                        "Lorg/spongepowered/asm/mixin/Mixin;");
            }
            if (ann == null || ann.values == null) return;
            for (int i = 0; i + 1 < ann.values.size(); i += 2) {
                Object key = ann.values.get(i);
                Object value = ann.values.get(i + 1);
                if ("value".equals(key) || "targets".equals(key)) {
                    collectTypeNames(value, out);
                }
            }
        }

        private static AnnotationNode findAnnotation(java.util.List<AnnotationNode> list, String desc) {
            if (list == null) return null;
            for (AnnotationNode ann : list) {
                if (desc.equals(ann.desc)) return ann;
            }
            return null;
        }

        private static void collectTypeNames(Object value, java.util.List<String> out) {
            if (value instanceof java.util.List<?> list) {
                for (Object item : list) collectTypeNames(item, out);
            } else if (value instanceof Type type) {
                if (type.getSort() == Type.ARRAY) type = type.getElementType();
                if (type.getSort() == Type.OBJECT) out.add(type.getInternalName());
            } else if (value instanceof String s && !s.isEmpty()) {
                out.add(s.replace('.', '/'));
            }
        }

        boolean isClassAccessible(String internalName) {
            if (internalName == null || internalName.startsWith("[")) return true;
            ClassNode node = read(internalName);
            if (node == null) return true;
            return isTargetAccessible(node) || samePackage(internalName);
        }

        boolean isMethodAccessible(String owner, String name, String desc) {
            if (!shouldInspect(owner)) return true;
            if (!isClassAccessible(owner)) return false;
            Integer access = findMethodAccess(owner, name, desc, new HashSet<>());
            if (access == null) return true;
            return (access & ACC_PUBLIC) != 0
                    || (samePackage(owner) && (access & ACC_PRIVATE) == 0);
        }

        boolean isFieldAccessible(String owner, String name, String desc) {
            if (!shouldInspect(owner)) return true;
            if (!isClassAccessible(owner)) return false;
            Integer access = findFieldAccess(owner, name, desc, new HashSet<>());
            if (access == null) return true;
            return (access & ACC_PUBLIC) != 0
                    || (samePackage(owner) && (access & ACC_PRIVATE) == 0);
        }

        boolean isConstructorAccessible(String owner, String desc) {
            if (!shouldInspect(owner)) return true;
            if (!isClassAccessible(owner)) return false;
            Integer access = findMethodAccess(owner, "<init>", desc, new HashSet<>());
            if (access == null) return true;
            return (access & ACC_PUBLIC) != 0
                    || (samePackage(owner) && (access & ACC_PRIVATE) == 0);
        }

        private boolean samePackage(String owner) {
            return !mixinPackage.isEmpty() && owner.startsWith(mixinPackage)
                    && owner.indexOf('/', mixinPackage.length()) < 0;
        }

        private boolean shouldInspect(String owner) {
            return owner != null && (owner.startsWith("net/minecraft/")
                    || owner.startsWith("com/mojang/")
                    || owner.equals(targetInternalName)
                    || (!mixinPackage.isEmpty() && owner.startsWith(mixinPackage)));
        }

        private Integer findMethodAccess(String owner, String name, String desc, Set<String> visited) {
            if (owner == null || !visited.add(owner)) return null;
            ClassNode node = read(owner);
            if (node == null) return null;
            if (node.methods != null) {
                for (MethodNode m : node.methods) {
                    if (m.name.equals(name) && m.desc.equals(desc)) return m.access;
                }
            }
            if (node.superName != null) {
                Integer access = findMethodAccess(node.superName, name, desc, visited);
                if (access != null) return access;
            }
            if (node.interfaces != null) {
                for (String itf : node.interfaces) {
                    Integer access = findMethodAccess(itf, name, desc, visited);
                    if (access != null) return access;
                }
            }
            return null;
        }

        private Integer findFieldAccess(String owner, String name, String desc, Set<String> visited) {
            if (owner == null || !visited.add(owner)) return null;
            ClassNode node = read(owner);
            if (node == null) return null;
            if (node.fields != null) {
                for (FieldNode f : node.fields) {
                    if (f.name.equals(name) && f.desc.equals(desc)) return f.access;
                }
            }
            if (node.superName != null) {
                Integer access = findFieldAccess(node.superName, name, desc, visited);
                if (access != null) return access;
            }
            if (node.interfaces != null) {
                for (String itf : node.interfaces) {
                    Integer access = findFieldAccess(itf, name, desc, visited);
                    if (access != null) return access;
                }
            }
            return null;
        }
    }

    private record FieldAccess(String getterName, String getterDesc,
                               String setterName, String setterDesc, Type type, boolean isStatic) {
    }

    private record MethodBridge(String name, String desc) {
    }

    public static byte[] generate(MixinDefinition def, String targetInternalName,
                                  String helperInternalName, ClassLoader loader) {
        return generate(def, targetInternalName, helperInternalName, loader, false);
    }

    /**
     * @param fastSideTable when true (Stage 4 loaded-schema path), mixin-private
     *                      instance fields use FastSideTableMode instead of ShadowSupport.
     */
    public static byte[] generate(MixinDefinition def, String targetInternalName,
                                  String helperInternalName, ClassLoader loader, boolean fastSideTable) {
        ClassNode fresh = new ClassNode();
        new ClassReader(def.bytes).accept(fresh, 0);

        ClassNode helper = new ClassNode();
        helper.version = def.classNode.version;
        helper.access = ACC_PUBLIC | ACC_FINAL | ACC_SUPER | ACC_SYNTHETIC;
        helper.name = helperInternalName;
        helper.superName = AsmUtil.OBJECT;

        Type targetType = Type.getObjectType(targetInternalName);
        AccessResolver resolver = new AccessResolver(loader, targetInternalName, def.mixinInternalName);
        Type selfType = helperSelfType(targetInternalName, loader);
        boolean targetAccessible = selfType.equals(targetType);
        ClassNode targetInfo = resolver.read(targetInternalName);
        boolean targetInterface = targetInfo != null && (targetInfo.access & ACC_INTERFACE) != 0;
        GenContext ctx = new GenContext(helperInternalName, targetInternalName, targetType,
                selfType, targetAccessible, targetInterface, resolver);
        Map<String, FieldAccess> shadowFields = new LinkedHashMap<>();
        Map<String, FieldAccess> sideFields = new LinkedHashMap<>();
        Map<String, MethodBridge> shadowMethods = new LinkedHashMap<>();

        int index = 0;
        for (FieldNode f : fresh.fields) {
            if (!def.shadowFields.containsKey(f.name)) {
                continue;
            }
            shadowFields.put(f.name, fieldAccess(Type.getType(f.desc), (f.access & ACC_STATIC) != 0,
                    selfType, "mixti$shadow$" + (index++)));
        }
        index = 0;
        for (FieldNode f : fresh.fields) {
            if (def.shadowFields.containsKey(f.name) || (f.access & ACC_STATIC) != 0) {
                continue;
            }
            sideFields.put(f.name, fieldAccess(Type.getType(f.desc), false, selfType,
                    "mixti$side$" + (index++)));
        }
        index = 0;
        for (MethodNode m : fresh.methods) {
            if (!def.shadowMethods.containsKey(MixinDefinition.methodKey(m))) {
                continue;
            }
            boolean isStatic = (m.access & ACC_STATIC) != 0;
            String desc = isStatic ? m.desc : AsmUtil.prependArgument(m.desc, selfType);
            shadowMethods.put(MixinDefinition.methodKey(m), new MethodBridge("mixti$shadow$call$" + (index++), desc));
        }

        // Copy own static fields.
        for (FieldNode f : fresh.fields) {
            if (def.shadowFields.containsKey(f.name) || (f.access & ACC_STATIC) == 0) {
                continue;
            }
            FieldNode copy = new FieldNode(f.access, f.name, f.desc, f.signature, f.value);
            copy.visibleAnnotations = null;
            copy.invisibleAnnotations = null;
            helper.fields.add(copy);
        }

        emitShadowFieldAccessors(helper, def, ctx, shadowFields);
        emitSideFieldAccessors(helper, def, ctx, sideFields, fastSideTable);
        emitShadowMethodBridges(helper, def, ctx, shadowMethods);
        emitAccessorHelpers(helper, def, ctx, loader);

        for (MethodNode original : fresh.methods) {
            String key = MixinDefinition.methodKey(original);
            if (original.name.equals("<init>")) {
                continue;
            }
            if (def.shadowMethods.containsKey(key)) {
                continue;
            }
            if (isAccessorMethod(def, key)) {
                continue;
            }
            if (original.instructions == null || original.instructions.size() == 0) {
                continue;
            }
            boolean isStatic = (original.access & ACC_STATIC) != 0;
            boolean isClinit = original.name.equals("<clinit>");
            original.desc = AsmUtil.remapCallbacks(
                    replaceMixinType(original.desc, def.mixinInternalName, targetInternalName));
            String newDesc = isStatic ? original.desc : AsmUtil.prependArgument(original.desc, selfType);
            int newAccess;
            String newName = original.name;
            if (isClinit) {
                newAccess = ACC_STATIC;
            } else {
                newAccess = ACC_PUBLIC | ACC_STATIC | ACC_SYNTHETIC;
                if ((original.access & ACC_VARARGS) != 0) {
                    newAccess |= ACC_VARARGS;
                }
            }
            if (def.overwriteMethods.contains(key)) {
                applyOverwriteInjections(def, original);
            }
            rewriteMethod(def, original, ctx, shadowFields, sideFields, shadowMethods);
            original.name = newName;
            original.desc = newDesc;
            original.access = newAccess;
            original.signature = null;
            original.localVariables = null;
            original.visibleLocalVariableAnnotations = null;
            original.invisibleLocalVariableAnnotations = null;
            original.visibleAnnotations = null;
            original.invisibleAnnotations = null;
            original.visibleParameterAnnotations = null;
            original.invisibleParameterAnnotations = null;
            original.parameters = null;
            original.maxLocals = 0;
            original.maxStack = 0;
            helper.methods.add(original);
        }

        if (def.hasConstructorInit) {
            emitConstructorInitializer(def, helper, ctx, fresh,
                    shadowFields, sideFields, shadowMethods);
        }

        ClassWriter cw = new AsmUtil.SafeClassWriter(loader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        helper.accept(cw);
        return cw.toByteArray();
    }

    private static void emitConstructorInitializer(MixinDefinition def, ClassNode helper,
                                                   GenContext ctx, ClassNode fresh,
                                                   Map<String, FieldAccess> shadowFields,
                                                   Map<String, FieldAccess> sideFields,
                                                   Map<String, MethodBridge> shadowMethods) {
        for (MethodNode ctor : fresh.methods) {
            if (!ctor.name.equals("<init>") || ctor.instructions == null) continue;
            boolean afterSuper = false;
            boolean writesOwnField = false;
            InsnList body = new InsnList();
            for (AbstractInsnNode insn = ctor.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (!afterSuper) {
                    if (insn instanceof MethodInsnNode mi && mi.getOpcode() == INVOKESPECIAL
                            && mi.name.equals("<init>")) {
                        afterSuper = true;
                    }
                    continue;
                }
                if (insn.getOpcode() == RETURN || insn.getOpcode() == ATHROW) break;
                if (insn.getOpcode() < 0) continue;
                if (insn instanceof FieldInsnNode f
                        && (f.getOpcode() == PUTFIELD || f.getOpcode() == PUTSTATIC)
                        && f.owner.equals(def.mixinInternalName)) {
                    writesOwnField = true;
                }
                body.add(insn);
            }
            if (!writesOwnField || body.size() == 0) continue;
            stripTrailingAssertionThrow(body);
            if (body.size() == 0) continue;
            body.add(new InsnNode(RETURN));
            MethodNode init = new MethodNode(ACC_PUBLIC | ACC_STATIC | ACC_SYNTHETIC,
                    "mixti$init", Type.getMethodDescriptor(Type.VOID_TYPE, ctx.selfType), null, null);
            init.instructions = body;
            rewriteMethod(def, init, ctx, shadowFields, sideFields, shadowMethods);
            helper.methods.add(init);
            return;
        }
    }

    /** Removes the conventional trailing {@code throw new AssertionError()} guard from merged mixin constructors. */
    private static void stripTrailingAssertionThrow(InsnList body) {
        AbstractInsnNode last = body.getLast();
        while (last != null && last.getOpcode() < 0) last = last.getPrevious();
        if (!(last instanceof MethodInsnNode m) || m.getOpcode() != INVOKESPECIAL
                || !m.name.equals("<init>") || !m.owner.equals("java/lang/AssertionError")) {
            return;
        }
        AbstractInsnNode newInsn = null;
        for (AbstractInsnNode cur = last.getPrevious(); cur != null; cur = cur.getPrevious()) {
            if (cur instanceof TypeInsnNode t && t.getOpcode() == NEW && t.desc.equals(m.owner)) {
                newInsn = cur;
                break;
            }
        }
        if (newInsn == null) return;
        for (AbstractInsnNode cur = newInsn; cur != null; ) {
            AbstractInsnNode next = cur.getNext();
            body.remove(cur);
            cur = next;
        }
    }

    private static boolean isInjectionHandler(MixinDefinition def, String key) {
        for (MixinDefinition.InjectionSpec spec : def.injections) {
            if (spec.handler != null && key.equals(spec.handler.key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAccessorMethod(MixinDefinition def, String key) {
        for (MixinDefinition.AccessorSpec spec : def.accessors) {
            if (MixinDefinition.methodKey(spec.methodName, spec.methodDesc).equals(key)) {
                return true;
            }
        }
        return false;
    }

    private static FieldAccess fieldAccess(Type type, boolean isStatic, Type targetType, String prefix) {
        String getterDesc = Type.getMethodDescriptor(type, isStatic ? new Type[0] : new Type[]{targetType});
        String setterDesc = Type.getMethodDescriptor(Type.VOID_TYPE,
                isStatic ? new Type[]{type} : new Type[]{targetType, type});
        return new FieldAccess(prefix + "$get", getterDesc, prefix + "$set", setterDesc, type, isStatic);
    }

    private static void emitShadowFieldAccessors(ClassNode helper, MixinDefinition def,
                                                 GenContext ctx,
                                                 Map<String, FieldAccess> fields) {
        for (Map.Entry<String, FieldAccess> entry : fields.entrySet()) {
            String name = entry.getKey();
            FieldAccess access = entry.getValue();
            int accessFlags = ACC_PUBLIC | ACC_STATIC | ACC_SYNTHETIC;

            MethodNode getter = new MethodNode(accessFlags, access.getterName(), access.getterDesc(), null, null);
            if (access.isStatic()) {
                getter.instructions.add(new InsnNode(ACONST_NULL));
            } else {
                getter.instructions.add(new VarInsnNode(ALOAD, 0));
            }
            ctx.emitTargetClass(getter.instructions);
            getter.instructions.add(new LdcInsnNode(name));
            AsmUtil.invokeStatic(getter.instructions, SHADOW_SUPPORT, "getAuto",
                    "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;");
            AsmUtil.unbox(getter.instructions, access.type());
            getter.instructions.add(new InsnNode(AsmUtil.returnOpcode(access.type())));
            helper.methods.add(getter);

            MethodNode setter = new MethodNode(accessFlags, access.setterName(), access.setterDesc(), null, null);
            int valueSlot = access.isStatic() ? 0 : 1;
            if (access.isStatic()) {
                setter.instructions.add(new InsnNode(ACONST_NULL));
            } else {
                setter.instructions.add(new VarInsnNode(ALOAD, 0));
            }
            ctx.emitTargetClass(setter.instructions);
            setter.instructions.add(new LdcInsnNode(name));
            AsmUtil.load(setter.instructions, access.type(), valueSlot);
            AsmUtil.box(setter.instructions, access.type());
            AsmUtil.invokeStatic(setter.instructions, SHADOW_SUPPORT, "setAuto",
                    "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Object;)V");
            setter.instructions.add(new InsnNode(RETURN));
            helper.methods.add(setter);
        }
    }

    private static void emitSideFieldAccessors(ClassNode helper, MixinDefinition def, GenContext ctx,
                                               Map<String, FieldAccess> fields, boolean fastSideTable) {
        String owner = fastSideTable ? "io/mikaple/mixti/shadow/FastSideTableMode" : SHADOW_SUPPORT;
        for (Map.Entry<String, FieldAccess> entry : fields.entrySet()) {
            String name = entry.getKey();
            FieldAccess access = entry.getValue();
            int accessFlags = ACC_PUBLIC | ACC_STATIC | ACC_SYNTHETIC;

            MethodNode getter = new MethodNode(accessFlags, access.getterName(), access.getterDesc(), null, null);
            getter.instructions.add(new VarInsnNode(ALOAD, 0));
            getter.instructions.add(new LdcInsnNode(def.mixinInternalName));
            getter.instructions.add(new LdcInsnNode(name));
            AsmUtil.invokeStatic(getter.instructions, owner, "getSide",
                    "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;");
            if (access.type().getSort() != Type.OBJECT && access.type().getSort() != Type.ARRAY) {
                var present = new org.objectweb.asm.tree.LabelNode();
                getter.instructions.add(new InsnNode(DUP));
                getter.instructions.add(new org.objectweb.asm.tree.JumpInsnNode(IFNONNULL, present));
                getter.instructions.add(new InsnNode(POP));
                AsmUtil.pushBoxedDefault(getter.instructions, access.type());
                getter.instructions.add(present);
            }
            AsmUtil.unbox(getter.instructions, access.type());
            getter.instructions.add(new InsnNode(AsmUtil.returnOpcode(access.type())));
            helper.methods.add(getter);

            MethodNode setter = new MethodNode(accessFlags, access.setterName(), access.setterDesc(), null, null);
            setter.instructions.add(new VarInsnNode(ALOAD, 0));
            setter.instructions.add(new LdcInsnNode(def.mixinInternalName));
            setter.instructions.add(new LdcInsnNode(name));
            AsmUtil.load(setter.instructions, access.type(), 1);
            AsmUtil.box(setter.instructions, access.type());
            AsmUtil.invokeStatic(setter.instructions, owner, "setSide",
                    "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V");
            setter.instructions.add(new InsnNode(RETURN));
            helper.methods.add(setter);
        }
    }

    private static void emitShadowMethodBridges(ClassNode helper, MixinDefinition def,
                                                GenContext ctx,
                                                Map<String, MethodBridge> bridges) {
        for (Map.Entry<String, MethodBridge> entry : bridges.entrySet()) {
            MethodNode source = def.shadowMethods.get(entry.getKey());
            MethodBridge bridge = entry.getValue();
            if (source == null) continue;
            boolean isStatic = (source.access & ACC_STATIC) != 0;
            Type methodType = Type.getMethodType(source.desc);
            Type[] args = methodType.getArgumentTypes();
            Type returnType = methodType.getReturnType();
            int accessFlags = ACC_PUBLIC | ACC_STATIC | ACC_SYNTHETIC;
            MethodNode m = new MethodNode(accessFlags, bridge.name(), bridge.desc(), null, null);
            InsnList insns = m.instructions;
            if (isStatic) {
                insns.add(new InsnNode(ACONST_NULL));
            } else {
                insns.add(new VarInsnNode(ALOAD, 0));
            }
            ctx.emitTargetClass(insns);
            insns.add(new LdcInsnNode(source.name));
            insns.add(new LdcInsnNode(source.desc));
            AsmUtil.pushBoolean(insns, isStatic);
            AsmUtil.pushInt(insns, args.length);
            insns.add(new TypeInsnNode(ANEWARRAY, AsmUtil.OBJECT));
            Type[] bridgeArgs = Type.getArgumentTypes(bridge.desc());
            int[] argSlots = new int[bridgeArgs.length];
            int slot = 0;
            for (int i = 0; i < bridgeArgs.length; i++) {
                argSlots[i] = slot;
                slot += bridgeArgs[i].getSize();
            }
            for (int i = 0; i < args.length; i++) {
                Type argType = args[i];
                int bridgeIndex = isStatic ? i : i + 1;
                insns.add(new InsnNode(DUP));
                AsmUtil.pushInt(insns, i);
                AsmUtil.load(insns, argType, argSlots[bridgeIndex]);
                AsmUtil.box(insns, argType);
                insns.add(new InsnNode(AASTORE));
            }
            AsmUtil.invokeStatic(insns, SHADOW_SUPPORT, "invoke",
                    "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;Z[Ljava/lang/Object;)Ljava/lang/Object;");
            if (returnType.getSort() == Type.VOID) {
                insns.add(new InsnNode(POP));
                insns.add(new InsnNode(RETURN));
            } else {
                AsmUtil.unbox(insns, returnType);
                insns.add(new InsnNode(AsmUtil.returnOpcode(returnType)));
            }
            helper.methods.add(m);
        }
    }

    private static void emitAccessorHelpers(ClassNode helper, MixinDefinition def,
                                            GenContext ctx, ClassLoader loader) {
        for (MixinDefinition.AccessorSpec spec : def.accessors) {
            Type originalType = Type.getMethodType(spec.methodDesc);
            String helperDesc = spec.methodStatic ? spec.methodDesc : AsmUtil.prependArgument(spec.methodDesc, ctx.selfType);
            int accessFlags = ACC_PUBLIC | ACC_STATIC | ACC_SYNTHETIC;
            MethodNode m = new MethodNode(accessFlags, spec.methodName, helperDesc, null, null);
            InsnList insns = m.instructions;

            if (spec.kind == MixinDefinition.AccessorKind.FIELD) {
                Type[] args = originalType.getArgumentTypes();
                if (args.length == 0) {
                    Type fieldType = originalType.getReturnType();
                    if (spec.methodStatic) {
                        insns.add(new InsnNode(ACONST_NULL));
                    } else {
                        insns.add(new VarInsnNode(ALOAD, 0));
                    }
                    ctx.emitTargetClass(insns);
                    insns.add(new LdcInsnNode(spec.targetName));
                    AsmUtil.invokeStatic(insns, SHADOW_SUPPORT, "getAuto",
                            "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;");
                    AsmUtil.unbox(insns, fieldType);
                    insns.add(new InsnNode(AsmUtil.returnOpcode(fieldType)));
                } else if (args.length == 1 && originalType.getReturnType().getSort() == Type.VOID) {
                    Type fieldType = args[0];
                    int valueSlot = spec.methodStatic ? 0 : 1;
                    if (spec.methodStatic) {
                        insns.add(new InsnNode(ACONST_NULL));
                    } else {
                        insns.add(new VarInsnNode(ALOAD, 0));
                    }
                    ctx.emitTargetClass(insns);
                    insns.add(new LdcInsnNode(spec.targetName));
                    AsmUtil.load(insns, fieldType, valueSlot);
                    AsmUtil.box(insns, fieldType);
                    AsmUtil.invokeStatic(insns, SHADOW_SUPPORT, "setAuto",
                            "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Object;)V");
                    insns.add(new InsnNode(RETURN));
                } else {
                    throw new MixtiException("Unsupported @Accessor method " + spec.methodName + spec.methodDesc);
                }
            } else {
                Type[] args = originalType.getArgumentTypes();
                Type returnType = originalType.getReturnType();
                Type[] helperArgs = Type.getArgumentTypes(helperDesc);
                int[] argSlots = slots(helperArgs);
                if (spec.methodStatic) {
                    insns.add(new InsnNode(ACONST_NULL));
                } else {
                    insns.add(new VarInsnNode(ALOAD, 0));
                }
                ctx.emitTargetClass(insns);
                insns.add(new LdcInsnNode(spec.targetName));
                insns.add(new LdcInsnNode(spec.methodDesc));
                AsmUtil.pushInt(insns, args.length);
                insns.add(new TypeInsnNode(ANEWARRAY, AsmUtil.OBJECT));
                for (int i = 0; i < args.length; i++) {
                    int helperIndex = spec.methodStatic ? i : i + 1;
                    insns.add(new InsnNode(DUP));
                    AsmUtil.pushInt(insns, i);
                    AsmUtil.load(insns, args[i], argSlots[helperIndex]);
                    AsmUtil.box(insns, args[i]);
                    insns.add(new InsnNode(AASTORE));
                }
                AsmUtil.invokeStatic(insns, SHADOW_SUPPORT, "invokeAuto",
                        "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;");
                if (returnType.getSort() == Type.VOID) {
                    insns.add(new InsnNode(POP));
                    insns.add(new InsnNode(RETURN));
                } else {
                    AsmUtil.unbox(insns, returnType);
                    insns.add(new InsnNode(AsmUtil.returnOpcode(returnType)));
                }
            }
            helper.methods.add(m);
        }
    }

    private static int[] slots(Type[] args) {
        int[] slots = new int[args.length];
        int slot = 0;
        for (int i = 0; i < args.length; i++) {
            slots[i] = slot;
            slot += args[i].getSize();
        }
        return slots;
    }

    private static boolean isCallbackType(Type t) {
        if (t.getSort() != Type.OBJECT) return false;
        String n = t.getInternalName();
        return n.equals("io/mikaple/mixti/callback/CallbackInfo")
                || n.equals("io/mikaple/mixti/callback/CallbackInfoReturnable")
                || n.equals("org/spongepowered/asm/mixin/injection/callback/CallbackInfo")
                || n.equals("org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable");
    }

    private static void applyOverwriteInjections(MixinDefinition def, MethodNode method) {
        for (MixinDefinition.InjectionSpec spec : def.injections) {
            if (spec.kind != MixinDefinition.Kind.MODIFY_VARIABLE) continue;
            if (!selectorMatchesMethod(spec.methods, method)) continue;
            for (MixinDefinition.AtSpec at : spec.ats) {
                if (!at.value.equals("INVOKE")) continue;
                String target = at.target;
                if (target == null || target.isEmpty()) continue;
                int semi = target.indexOf(';');
                int open = target.indexOf('(', semi < 0 ? 0 : semi);
                if (!target.startsWith("L") || semi < 0 || open < 0) continue;
                String owner = target.substring(1, semi);
                String name = target.substring(semi + 1, open);
                String desc = target.substring(open);
                int count = 0;
                java.util.List<AbstractInsnNode> points = new java.util.ArrayList<>();
                for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (!(insn instanceof MethodInsnNode m)) continue;
                    if (!m.owner.equals(owner) || !m.name.equals(name) || !m.desc.equals(desc)) continue;
                    int cur = count++;
                    if (at.ordinal >= 0 && cur != at.ordinal) continue;
                    points.add(m);
                }
                for (AbstractInsnNode point : points) {
                    injectOverwriteModifyVariable(def, method, spec, at, point);
                }
            }
        }
    }

    private static boolean selectorMatchesMethod(java.util.List<String> selectors, MethodNode method) {
        for (String selector : selectors) {
            String s = selector.trim();
            int open = s.indexOf('(');
            if (open < 0) {
                if (s.equals(method.name)) return true;
            } else {
                String name = s.substring(0, open).trim();
                String desc = s.substring(open).trim();
                if (name.equals(method.name) && desc.equals(method.desc)) return true;
            }
        }
        return false;
    }

    private static void injectOverwriteModifyVariable(MixinDefinition def, MethodNode method,
                                                      MixinDefinition.InjectionSpec spec,
                                                      MixinDefinition.AtSpec at,
                                                      AbstractInsnNode point) {
        MixinDefinition.HandlerInfo handler = spec.handler;
        if (handler == null) return;
        Type[] handlerArgs = Type.getArgumentTypes(handler.desc);
        int normalIndex = -1;
        for (int i = 0; i < handlerArgs.length; i++) {
            if (handler.localSugars.containsKey(i) || handler.shareSugars.containsKey(i)) continue;
            Type t = handlerArgs[i];
            if (isCallbackType(t)) continue;
            normalIndex = i;
            break;
        }
        if (normalIndex < 0) return;
        Type paramType = handlerArgs[normalIndex];
        int pointIndex = method.instructions.indexOf(point);
        int slot = -1;
        if (spec.index >= 0) {
            slot = spec.index;
        } else if (method.localVariables != null) {
            int ordinal = spec.ordinal >= 0 ? spec.ordinal : 0;
            int seen = 0;
            for (org.objectweb.asm.tree.LocalVariableNode lv : method.localVariables) {
                if (!Type.getType(lv.desc).equals(paramType)) continue;
                if (!spec.names.isEmpty() && !spec.names.contains(lv.name)) continue;
                int start = method.instructions.indexOf(lv.start);
                int end = method.instructions.indexOf(lv.end);
                if (pointIndex < start || pointIndex >= end) continue;
                if (seen++ == ordinal) {
                    slot = lv.index;
                    break;
                }
            }
        }
        if (slot < 0) return;
        InsnList code = new InsnList();
        if (!handler.isStatic) {
            code.add(new VarInsnNode(ALOAD, 0));
        }
        AsmUtil.load(code, paramType, slot);
        code.add(new MethodInsnNode(handler.isStatic ? INVOKESTATIC : INVOKEVIRTUAL,
                def.mixinInternalName, handler.name, handler.desc, false));
        AsmUtil.store(code, Type.getReturnType(handler.desc), slot);
        if ("AFTER".equals(at.shift)) {
            method.instructions.insert(point, code);
        } else {
            method.instructions.insertBefore(point, code);
        }
    }

    private static void rewriteMethod(MixinDefinition def, MethodNode method,
                                      GenContext ctx,
                                      Map<String, FieldAccess> shadowFields,
                                      Map<String, FieldAccess> sideFields,
                                      Map<String, MethodBridge> shadowMethods) {
        int[] scratchLocal = {Math.max(method.maxLocals, 1)};
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; ) {
            AbstractInsnNode next = insn.getNext();
            if (insn instanceof FieldInsnNode f) {
                f.desc = replaceMixinType(f.desc, def.mixinInternalName, ctx.targetInternalName);
                if (f.owner.equals(def.mixinInternalName)) {
                    FieldAccess shadow = shadowFields.get(f.name);
                    if (shadow != null) {
                        boolean get = f.getOpcode() == GETFIELD || f.getOpcode() == GETSTATIC;
                        method.instructions.set(insn, new MethodInsnNode(INVOKESTATIC, ctx.helperName,
                                get ? shadow.getterName() : shadow.setterName(),
                                get ? shadow.getterDesc() : shadow.setterDesc(), false));
                    } else {
                        FieldAccess side = sideFields.get(f.name);
                        if (side != null) {
                            boolean get = f.getOpcode() == GETFIELD || f.getOpcode() == GETSTATIC;
                            method.instructions.set(insn, new MethodInsnNode(INVOKESTATIC, ctx.helperName,
                                    get ? side.getterName() : side.setterName(),
                                    get ? side.getterDesc() : side.setterDesc(), false));
                        } else {
                            FieldNode own = def.ownFields.get(f.name);
                            if (own != null && (own.access & ACC_STATIC) != 0) {
                                f.owner = ctx.helperName;
                            } else if (f.getOpcode() == GETFIELD || f.getOpcode() == PUTFIELD
                                    || f.getOpcode() == GETSTATIC || f.getOpcode() == PUTSTATIC) {
                                // Sponge Mixin lets a mixin reference fields inherited from
                                // the target/superclass through the mixin type name. A direct
                                // field instruction in the helper could violate protected or
                                // cross-classloader access checks, so lower it through
                                // ShadowSupport like a shadow field access.
                                lowerFieldAccess(method, insn, f, ctx,
                                        ctx.targetInternalName, ctx.targetAccessible);
                            }
                        }
                    }
                } else if (f.getOpcode() == GETFIELD || f.getOpcode() == PUTFIELD
                        || f.getOpcode() == GETSTATIC || f.getOpcode() == PUTSTATIC) {
                    if (!ctx.resolver.isFieldAccessible(f.owner, f.name, f.desc)) {
                        lowerFieldAccess(method, insn, f, ctx, f.owner,
                                ctx.resolver.isClassAccessible(f.owner));
                    }
                }
            } else if (insn instanceof MethodInsnNode m) {
                m.desc = replaceMixinType(m.desc, def.mixinInternalName, ctx.targetInternalName);
                if (m.getOpcode() == INVOKESPECIAL && m.itf && !m.owner.equals(def.mixinInternalName)) {
                    rewriteSuperInterfaceCall(method, insn, m, ctx);
                    insn = next;
                    continue;
                }
                if (m.getOpcode() == INVOKESPECIAL && !m.itf && !m.name.equals("<init>")
                        && !m.owner.equals(ctx.targetInternalName)
                        && !m.owner.equals(def.mixinInternalName)) {
                    rewriteSuperClassCall(method, insn, m, ctx);
                    insn = next;
                    continue;
                }
                String remappedOwner = AsmUtil.remapCallbackOwner(m.owner);
                boolean remapped = false;
                if (!remappedOwner.equals(m.owner)) {
                    m.owner = remappedOwner;
                    m.desc = AsmUtil.remapCallbacks(m.desc);
                    remapped = true;
                }
                if (m.owner.equals(def.mixinInternalName)) {
                    String key = MixinDefinition.methodKey(m.name, m.desc);
                    MethodBridge bridge = shadowMethods.get(key);
                    if (bridge != null) {
                        method.instructions.set(insn, new MethodInsnNode(INVOKESTATIC, ctx.helperName,
                                bridge.name(), bridge.desc(), false));
                    } else {
                        MethodNode own = def.methods.get(key);
                        if (own != null) {
                            boolean calledStatic = (own.access & ACC_STATIC) != 0;
                            boolean virtual = !calledStatic && (own.access & ACC_PRIVATE) == 0
                                    && !isInjectionHandler(def, key) && !isAccessorMethod(def, key)
                                    && !m.name.equals("<init>");
                            if (virtual) {
                                boolean direct = ctx.targetAccessible && (own.access & ACC_PUBLIC) != 0;
                                if (direct) {
                                    m.owner = ctx.targetInternalName;
                                    m.itf = ctx.targetInterface;
                                    m.setOpcode(ctx.targetInterface ? INVOKEINTERFACE : INVOKEVIRTUAL);
                                } else {
                                    InsnList code = lowerVirtualCall(m, ctx, scratchLocal);
                                    method.maxLocals = Math.max(method.maxLocals, scratchLocal[0]);
                                    method.instructions.insertBefore(insn, code);
                                    method.instructions.remove(insn);
                                }
                            } else {
                                String mappedDesc = AsmUtil.remapCallbacks(m.desc);
                                String desc = calledStatic ? mappedDesc
                                        : AsmUtil.prependArgument(mappedDesc, ctx.selfType);
                                method.instructions.set(insn, new MethodInsnNode(INVOKESTATIC, ctx.helperName,
                                        m.name, desc, false));
                            }
                        } else if (!m.name.equals("<init>")) {
                            // Sponge Mixin lets a mixin call target methods directly through
                            // its own type name (e.g. this.getMaxY() inherited from the target).
                            // A direct call from the separate helper class can fail protected
                            // or cross-classloader access checks, so lower it through
                            // ShadowSupport reflection just like an @Invoker method.
                            InsnList code = lowerMethodCall(m, ctx.selfType, ctx.targetInternalName,
                                    ctx.targetAccessible, ctx, scratchLocal);
                            method.maxLocals = Math.max(method.maxLocals, scratchLocal[0]);
                            method.instructions.insertBefore(insn, code);
                            method.instructions.remove(insn);
                        } else if (m.getOpcode() == INVOKEVIRTUAL || m.getOpcode() == INVOKEINTERFACE
                                || m.getOpcode() == INVOKESPECIAL) {
                            m.owner = ctx.targetInternalName;
                        }
                    }
                } else if (!remapped && !m.name.equals("<init>")
                        && !ctx.resolver.isMethodAccessible(m.owner, m.name, m.desc)) {
                    Type receiverType = ctx.receiverStackType(m.owner);
                    boolean ownerAccessible = ctx.resolver.isClassAccessible(m.owner);
                    InsnList code = lowerMethodCall(m, receiverType, m.owner, ownerAccessible, ctx, scratchLocal);
                    method.maxLocals = Math.max(method.maxLocals, scratchLocal[0]);
                    method.instructions.insertBefore(insn, code);
                    method.instructions.remove(insn);
                } else if (!remapped && m.getOpcode() == INVOKESPECIAL && m.name.equals("<init>")
                        && !ctx.resolver.isConstructorAccessible(m.owner, m.desc)) {
                    lowerConstructorCall(method, insn, m, ctx, scratchLocal);
                    method.maxLocals = Math.max(method.maxLocals, scratchLocal[0]);
                }
            } else if (insn instanceof InvokeDynamicInsnNode indy) {
                indy.desc = replaceMixinType(indy.desc, def.mixinInternalName, ctx.targetInternalName);
                indy.bsm = rewriteHandle(def, indy.bsm, ctx.helperName, ctx.selfType, shadowMethods);
                if (indy.bsmArgs != null) {
                    for (int i = 0; i < indy.bsmArgs.length; i++) {
                        indy.bsmArgs[i] = rewriteConstant(def, indy.bsmArgs[i], ctx.helperName, ctx.selfType,
                                ctx.targetInternalName, shadowMethods);
                    }
                }
            } else if (insn instanceof LdcInsnNode ldc) {
                Object rewritten = rewriteConstant(def, ldc.cst, ctx.helperName, ctx.selfType,
                        ctx.targetInternalName, shadowMethods);
                if (rewritten instanceof Type t && !ctx.targetAccessible
                        && t.getSort() == Type.OBJECT) {
                    String targetDesc = "L" + ctx.targetInternalName + ";";
                    if (targetDesc.equals(t.getDescriptor())) {
                        InsnList code = new InsnList();
                        ctx.emitTargetClass(code);
                        method.instructions.insertBefore(insn, code);
                        method.instructions.remove(insn);
                    } else if (!ctx.resolver.isClassAccessible(t.getInternalName())) {
                        InsnList code = new InsnList();
                        ctx.emitClassConstant(code, t.getInternalName(), false);
                        method.instructions.insertBefore(insn, code);
                        method.instructions.remove(insn);
                    } else {
                        ldc.cst = rewritten;
                    }
                } else {
                    ldc.cst = rewritten;
                }
            } else if (insn instanceof TypeInsnNode typeInsn) {
                if (def.mixinInternalName.equals(typeInsn.desc)) {
                    if (typeInsn.getOpcode() == CHECKCAST && !ctx.targetAccessible) {
                        method.instructions.remove(insn);
                        insn = next;
                        continue;
                    }
                    typeInsn.desc = ctx.targetInternalName;
                } else {
                    String wrapped = "L" + typeInsn.desc + ";";
                    String remapped = AsmUtil.remapCallbacks(wrapped);
                    if (!remapped.equals(wrapped)) {
                        typeInsn.desc = remapped.substring(1, remapped.length() - 1);
                    }
                }
            }
            insn = next;
        }
    }

    private static void lowerFieldAccess(MethodNode method, AbstractInsnNode insn,
                                         FieldInsnNode f, GenContext ctx,
                                         String ownerInternal, boolean ownerAccessible) {
        Type fieldType = Type.getType(f.desc);
        InsnList code = new InsnList();
        int opcode = f.getOpcode();
        if (opcode == GETFIELD) {
            ctx.emitClassConstant(code, ownerInternal, ownerAccessible);
            code.add(new LdcInsnNode(f.name));
            AsmUtil.invokeStatic(code, SHADOW_SUPPORT, "getAuto",
                    "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;");
            AsmUtil.unbox(code, fieldType);
        } else if (opcode == GETSTATIC) {
            code.add(new InsnNode(ACONST_NULL));
            ctx.emitClassConstant(code, ownerInternal, ownerAccessible);
            code.add(new LdcInsnNode(f.name));
            AsmUtil.invokeStatic(code, SHADOW_SUPPORT, "getAuto",
                    "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;");
            AsmUtil.unbox(code, fieldType);
        } else if (opcode == PUTFIELD) {
            AsmUtil.box(code, fieldType);
            ctx.emitClassConstant(code, ownerInternal, ownerAccessible);
            code.add(new LdcInsnNode(f.name));
            AsmUtil.invokeStatic(code, SHADOW_SUPPORT, "setAutoValue",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;)V");
        } else {
            AsmUtil.box(code, fieldType);
            ctx.emitClassConstant(code, ownerInternal, ownerAccessible);
            code.add(new LdcInsnNode(f.name));
            AsmUtil.invokeStatic(code, SHADOW_SUPPORT, "setAutoStatic",
                    "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;)V");
        }
        method.instructions.insertBefore(insn, code);
        method.instructions.remove(insn);
    }

    private static void lowerConstructorCall(MethodNode method, AbstractInsnNode insn,
                                             MethodInsnNode call, GenContext ctx,
                                             int[] scratchLocal) {
        AbstractInsnNode newInsn = null;
        for (AbstractInsnNode cur = insn.getPrevious(); cur != null; cur = cur.getPrevious()) {
            if (cur instanceof TypeInsnNode t && t.getOpcode() == NEW && t.desc.equals(call.owner)) {
                newInsn = cur;
                break;
            }
        }
        if (newInsn == null) {
            throw new MixtiException("Unable to locate NEW instruction for inaccessible constructor "
                    + call.owner + call.desc);
        }
        AbstractInsnNode dupInsn = newInsn.getNext();
        while (dupInsn != null && dupInsn.getOpcode() < 0) dupInsn = dupInsn.getNext();
        if (dupInsn == null || dupInsn.getOpcode() != DUP) {
            throw new MixtiException("Unsupported NEW pattern for inaccessible constructor "
                    + call.owner + call.desc);
        }
        Type[] argTypes = Type.getArgumentTypes(call.desc);
        int[] slots = new int[argTypes.length];
        for (int i = 0; i < argTypes.length; i++) {
            slots[i] = scratchLocal[0];
            scratchLocal[0] += argTypes[i].getSize();
        }
        InsnList code = new InsnList();
        for (int i = argTypes.length - 1; i >= 0; i--) {
            AsmUtil.store(code, argTypes[i], slots[i]);
        }
        boolean ownerAccessible = ctx.resolver.isClassAccessible(call.owner);
        code.add(new InsnNode(ACONST_NULL));
        ctx.emitClassConstant(code, call.owner, ownerAccessible);
        code.add(new LdcInsnNode("<init>"));
        code.add(new LdcInsnNode(call.desc));
        AsmUtil.pushInt(code, argTypes.length);
        code.add(new TypeInsnNode(ANEWARRAY, AsmUtil.OBJECT));
        for (int i = 0; i < argTypes.length; i++) {
            code.add(new InsnNode(DUP));
            AsmUtil.pushInt(code, i);
            AsmUtil.load(code, argTypes[i], slots[i]);
            AsmUtil.box(code, argTypes[i]);
            code.add(new InsnNode(AASTORE));
        }
        AsmUtil.invokeStatic(code, SHADOW_SUPPORT, "invokeAuto",
                "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;");
        code.add(new TypeInsnNode(CHECKCAST, call.owner));
        method.instructions.insertBefore(insn, code);
        method.instructions.remove(newInsn);
        method.instructions.remove(dupInsn);
        method.instructions.remove(insn);
    }

    private static InsnList lowerVirtualCall(MethodInsnNode call, GenContext ctx, int[] scratchLocal) {
        Type methodType = Type.getMethodType(call.desc);
        Type[] argTypes = methodType.getArgumentTypes();
        Type returnType = methodType.getReturnType();
        int[] slots = new int[argTypes.length];
        for (int i = 0; i < argTypes.length; i++) {
            slots[i] = scratchLocal[0];
            scratchLocal[0] += argTypes[i].getSize();
        }
        InsnList code = new InsnList();
        for (int i = argTypes.length - 1; i >= 0; i--) {
            AsmUtil.store(code, argTypes[i], slots[i]);
        }
        code.add(new LdcInsnNode(call.name));
        code.add(new LdcInsnNode(call.desc));
        AsmUtil.pushInt(code, argTypes.length);
        code.add(new TypeInsnNode(ANEWARRAY, AsmUtil.OBJECT));
        for (int i = 0; i < argTypes.length; i++) {
            code.add(new InsnNode(DUP));
            AsmUtil.pushInt(code, i);
            AsmUtil.load(code, argTypes[i], slots[i]);
            AsmUtil.box(code, argTypes[i]);
            code.add(new InsnNode(AASTORE));
        }
        AsmUtil.invokeStatic(code, SHADOW_SUPPORT, "invokeVirtualAuto",
                "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;");
        if (returnType.getSort() == Type.VOID) {
            code.add(new InsnNode(POP));
        } else {
            AsmUtil.unbox(code, returnType);
        }
        return code;
    }

    private static InsnList lowerMethodCall(MethodInsnNode call, Type receiverType,
                                            String ownerInternal, boolean ownerAccessible,
                                            GenContext ctx, int[] scratchLocal) {
        Type methodType = Type.getMethodType(call.desc);
        Type[] argTypes = methodType.getArgumentTypes();
        Type returnType = methodType.getReturnType();
        boolean isStatic = call.getOpcode() == INVOKESTATIC;
        List<Type> operandTypes = new ArrayList<>();
        if (!isStatic) {
            operandTypes.add(receiverType);
        }
        for (Type argType : argTypes) {
            operandTypes.add(argType);
        }
        int[] slots = new int[operandTypes.size()];
        for (int i = 0; i < operandTypes.size(); i++) {
            slots[i] = scratchLocal[0];
            scratchLocal[0] += operandTypes.get(i).getSize();
        }
        InsnList code = new InsnList();
        for (int i = operandTypes.size() - 1; i >= 0; i--) {
            AsmUtil.store(code, operandTypes.get(i), slots[i]);
        }
        if (isStatic) {
            code.add(new InsnNode(ACONST_NULL));
        } else {
            AsmUtil.load(code, receiverType, slots[0]);
        }
        ctx.emitClassConstant(code, ownerInternal, ownerAccessible);
        code.add(new LdcInsnNode(call.name));
        code.add(new LdcInsnNode(call.desc));
        AsmUtil.pushInt(code, argTypes.length);
        code.add(new TypeInsnNode(ANEWARRAY, AsmUtil.OBJECT));
        int argBase = isStatic ? 0 : 1;
        for (int i = 0; i < argTypes.length; i++) {
            code.add(new InsnNode(DUP));
            AsmUtil.pushInt(code, i);
            AsmUtil.load(code, argTypes[i], slots[argBase + i]);
            AsmUtil.box(code, argTypes[i]);
            code.add(new InsnNode(AASTORE));
        }
        AsmUtil.invokeStatic(code, SHADOW_SUPPORT, "invokeAuto",
                "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;");
        if (returnType.getSort() == Type.VOID) {
            code.add(new InsnNode(POP));
        } else {
            AsmUtil.unbox(code, returnType);
        }
        return code;
    }

    private static void rewriteSuperInterfaceCall(MethodNode method, AbstractInsnNode insn,
                                                  MethodInsnNode call, GenContext ctx) {
        rewriteSuperCall(method, insn, call, "invokeSuperDefault", ctx);
    }

    private static void rewriteSuperClassCall(MethodNode method, AbstractInsnNode insn,
                                              MethodInsnNode call, GenContext ctx) {
        rewriteSuperCall(method, insn, call, "invokeSuper", ctx);
    }

    private static void rewriteSuperCall(MethodNode method, AbstractInsnNode insn, MethodInsnNode call,
                                         String helperMethod, GenContext ctx) {
        String dispatchOwner = "invokeSuper".equals(helperMethod)
                ? ctx.resolver.resolveMixinSuperTarget(call.owner, ctx.targetInternalName)
                : call.owner;
        Type[] argTypes = Type.getArgumentTypes(call.desc);
        Type retType = Type.getReturnType(call.desc);
        int baseSlot = Math.max(method.maxLocals, 1);
        int[] slots = new int[argTypes.length];
        int slot = baseSlot;
        for (int i = 0; i < argTypes.length; i++) {
            slots[i] = slot;
            slot += argTypes[i].getSize();
        }
        InsnList code = new InsnList();
        for (int i = argTypes.length - 1; i >= 0; i--) {
            AsmUtil.store(code, argTypes[i], slots[i]);
        }
        // receiver is below the spilled arguments on the stack
        ctx.emitClassConstant(code, dispatchOwner, ctx.resolver.isClassAccessible(dispatchOwner));
        code.add(new LdcInsnNode(call.name));
        code.add(new LdcInsnNode(call.desc));
        AsmUtil.pushInt(code, argTypes.length);
        code.add(new TypeInsnNode(ANEWARRAY, AsmUtil.OBJECT));
        for (int i = 0; i < argTypes.length; i++) {
            code.add(new InsnNode(DUP));
            AsmUtil.pushInt(code, i);
            AsmUtil.load(code, argTypes[i], slots[i]);
            AsmUtil.box(code, argTypes[i]);
            code.add(new InsnNode(AASTORE));
        }
        AsmUtil.invokeStatic(code, SHADOW_SUPPORT, helperMethod,
                "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;");
        if (retType.getSort() == Type.VOID) {
            code.add(new InsnNode(POP));
        } else {
            AsmUtil.unbox(code, retType);
        }
        method.instructions.insertBefore(insn, code);
        method.instructions.remove(insn);
    }

    private static Object rewriteConstant(MixinDefinition def, Object value, String helperInternal, Type targetType,
                                          String targetInternalName, Map<String, MethodBridge> shadowMethods) {
        if (value instanceof Handle h) {
            return rewriteHandle(def, h, helperInternal, targetType, shadowMethods);
        }
        if (value instanceof ConstantDynamic cd) {
            Handle bsm = rewriteHandle(def, cd.getBootstrapMethod(), helperInternal, targetType, shadowMethods);
            Object[] args = new Object[cd.getBootstrapMethodArgumentCount()];
            for (int i = 0; i < args.length; i++) {
                args[i] = rewriteConstant(def, cd.getBootstrapMethodArgument(i), helperInternal, targetType,
                        targetInternalName, shadowMethods);
            }
            return new ConstantDynamic(cd.getName(),
                    replaceMixinType(cd.getDescriptor(), def.mixinInternalName, targetInternalName), bsm, args);
        }
        if (value instanceof Type t) {
            String desc = replaceMixinType(t.getDescriptor(), def.mixinInternalName, targetInternalName);
            if (!desc.equals(t.getDescriptor())) {
                return Type.getType(desc);
            }
        }
        return value;
    }

    private static String replaceMixinType(String desc, String mixinInternal, String targetInternal) {
        return desc.replace("L" + mixinInternal + ";", "L" + targetInternal + ";");
    }

    private static Handle rewriteHandle(MixinDefinition def, Handle handle, String helperInternal, Type targetType,
                                        Map<String, MethodBridge> shadowMethods) {
        if (handle == null || !handle.getOwner().equals(def.mixinInternalName)) {
            return handle;
        }
        String key = MixinDefinition.methodKey(handle.getName(), handle.getDesc());
        MethodBridge shadowBridge = shadowMethods.get(key);
        if (shadowBridge != null) {
            return new Handle(H_INVOKESTATIC, helperInternal, shadowBridge.name(), shadowBridge.desc(), false);
        }
        MethodNode own = def.methods.get(key);
        if (own == null) {
            return handle;
        }
        boolean isStatic = (own.access & ACC_STATIC) != 0;
        String desc = isStatic ? handle.getDesc() : AsmUtil.prependArgument(handle.getDesc(), targetType);
        return new Handle(H_INVOKESTATIC, helperInternal, handle.getName(), desc, false);
    }
}
