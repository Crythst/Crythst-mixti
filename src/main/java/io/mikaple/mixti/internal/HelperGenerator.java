package io.mikaple.mixti.internal;

import io.mikaple.mixti.MixtiException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Generates a static-only helper class from a mixin class using ASM.
 * Instance methods become static methods with the target object at slot 0.
 */
public final class HelperGenerator implements Opcodes {
    private static final String SHADOW_SUPPORT = "io/mikaple/mixti/internal/ShadowSupport";

    private HelperGenerator() {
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
        Map<String, FieldAccess> shadowFields = new LinkedHashMap<>();
        Map<String, FieldAccess> sideFields = new LinkedHashMap<>();
        Map<String, MethodBridge> shadowMethods = new LinkedHashMap<>();

        int index = 0;
        for (FieldNode f : fresh.fields) {
            if (!def.shadowFields.containsKey(f.name)) {
                continue;
            }
            shadowFields.put(f.name, fieldAccess(Type.getType(f.desc), (f.access & ACC_STATIC) != 0,
                    targetType, "mixti$shadow$" + (index++)));
        }
        index = 0;
        for (FieldNode f : fresh.fields) {
            if (def.shadowFields.containsKey(f.name) || (f.access & ACC_STATIC) != 0) {
                continue;
            }
            sideFields.put(f.name, fieldAccess(Type.getType(f.desc), false, targetType,
                    "mixti$side$" + (index++)));
        }
        index = 0;
        for (MethodNode m : fresh.methods) {
            if (!def.shadowMethods.containsKey(MixinDefinition.methodKey(m))) {
                continue;
            }
            boolean isStatic = (m.access & ACC_STATIC) != 0;
            String desc = isStatic ? m.desc : AsmUtil.prependArgument(m.desc, targetType);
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

        emitShadowFieldAccessors(helper, def, targetInternalName, targetType, shadowFields);
        emitSideFieldAccessors(helper, def, targetType, sideFields, fastSideTable);
        emitShadowMethodBridges(helper, def, targetInternalName, targetType, shadowMethods);
        emitAccessorHelpers(helper, def, targetInternalName, targetType, loader);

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
            String newDesc = isStatic ? original.desc : AsmUtil.prependArgument(original.desc, targetType);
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
            rewriteMethod(def, original, helper.name, targetInternalName, targetType,
                    shadowFields, sideFields, shadowMethods);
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

        ClassWriter cw = new AsmUtil.SafeClassWriter(loader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        helper.accept(cw);
        return cw.toByteArray();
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
                                                 String targetInternalName, Type targetType,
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
            getter.instructions.add(new LdcInsnNode(Type.getObjectType(targetInternalName)));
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
            setter.instructions.add(new LdcInsnNode(Type.getObjectType(targetInternalName)));
            setter.instructions.add(new LdcInsnNode(name));
            AsmUtil.load(setter.instructions, access.type(), valueSlot);
            AsmUtil.box(setter.instructions, access.type());
            AsmUtil.invokeStatic(setter.instructions, SHADOW_SUPPORT, "setAuto",
                    "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Object;)V");
            setter.instructions.add(new InsnNode(RETURN));
            helper.methods.add(setter);
        }
    }

    private static void emitSideFieldAccessors(ClassNode helper, MixinDefinition def, Type targetType,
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
                                                String targetInternalName, Type targetType,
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
            insns.add(new LdcInsnNode(Type.getObjectType(targetInternalName)));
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
                                            String targetInternalName, Type targetType, ClassLoader loader) {
        for (MixinDefinition.AccessorSpec spec : def.accessors) {
            Type originalType = Type.getMethodType(spec.methodDesc);
            String helperDesc = spec.methodStatic ? spec.methodDesc : AsmUtil.prependArgument(spec.methodDesc, targetType);
            int accessFlags = ACC_PUBLIC | ACC_STATIC | ACC_SYNTHETIC;
            MethodNode m = new MethodNode(accessFlags, spec.methodName, helperDesc, null, null);
            InsnList insns = m.instructions;
            String ownerClass = targetInternalName;

            if (spec.kind == MixinDefinition.AccessorKind.FIELD) {
                Type[] args = originalType.getArgumentTypes();
                if (args.length == 0) {
                    Type fieldType = originalType.getReturnType();
                    if (spec.methodStatic) {
                        insns.add(new InsnNode(ACONST_NULL));
                    } else {
                        insns.add(new VarInsnNode(ALOAD, 0));
                    }
                    insns.add(new LdcInsnNode(Type.getObjectType(ownerClass)));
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
                    insns.add(new LdcInsnNode(Type.getObjectType(ownerClass)));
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
                insns.add(new LdcInsnNode(Type.getObjectType(ownerClass)));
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

    private static void rewriteMethod(MixinDefinition def, MethodNode method, String helperInternal,
                                      String targetInternalName, Type targetType,
                                      Map<String, FieldAccess> shadowFields,
                                      Map<String, FieldAccess> sideFields,
                                      Map<String, MethodBridge> shadowMethods) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; ) {
            AbstractInsnNode next = insn.getNext();
            if (insn instanceof FieldInsnNode f) {
                if (f.owner.equals(def.mixinInternalName)) {
                    FieldAccess shadow = shadowFields.get(f.name);
                    if (shadow != null) {
                        boolean get = f.getOpcode() == GETFIELD || f.getOpcode() == GETSTATIC;
                        method.instructions.set(insn, new MethodInsnNode(INVOKESTATIC, helperInternal,
                                get ? shadow.getterName() : shadow.setterName(),
                                get ? shadow.getterDesc() : shadow.setterDesc(), false));
                    } else {
                        FieldAccess side = sideFields.get(f.name);
                        if (side != null) {
                            boolean get = f.getOpcode() == GETFIELD || f.getOpcode() == GETSTATIC;
                            method.instructions.set(insn, new MethodInsnNode(INVOKESTATIC, helperInternal,
                                    get ? side.getterName() : side.setterName(),
                                    get ? side.getterDesc() : side.setterDesc(), false));
                        } else {
                            FieldNode own = def.ownFields.get(f.name);
                            if (own != null && (own.access & ACC_STATIC) != 0) {
                                f.owner = helperInternal;
                            }
                        }
                    }
                }
            } else if (insn instanceof MethodInsnNode m) {
                if (m.owner.equals(def.mixinInternalName)) {
                    String key = MixinDefinition.methodKey(m.name, m.desc);
                    MethodBridge bridge = shadowMethods.get(key);
                    if (bridge != null) {
                        method.instructions.set(insn, new MethodInsnNode(INVOKESTATIC, helperInternal,
                                bridge.name(), bridge.desc(), false));
                    } else {
                        MethodNode own = def.methods.get(key);
                        if (own != null) {
                            boolean calledStatic = (own.access & ACC_STATIC) != 0;
                            String desc = calledStatic ? m.desc : AsmUtil.prependArgument(m.desc, targetType);
                            method.instructions.set(insn, new MethodInsnNode(INVOKESTATIC, helperInternal,
                                    m.name, desc, false));
                        }
                    }
                }
            } else if (insn instanceof InvokeDynamicInsnNode indy) {
                indy.desc = replaceMixinType(indy.desc, def.mixinInternalName, targetInternalName);
                indy.bsm = rewriteHandle(def, indy.bsm, helperInternal, targetType);
                if (indy.bsmArgs != null) {
                    for (int i = 0; i < indy.bsmArgs.length; i++) {
                        indy.bsmArgs[i] = rewriteConstant(def, indy.bsmArgs[i], helperInternal, targetType,
                                targetInternalName);
                    }
                }
            } else if (insn instanceof LdcInsnNode ldc) {
                ldc.cst = rewriteConstant(def, ldc.cst, helperInternal, targetType, targetInternalName);
            }
            insn = next;
        }
    }

    private static Object rewriteConstant(MixinDefinition def, Object value, String helperInternal, Type targetType,
                                          String targetInternalName) {
        if (value instanceof Handle h) {
            return rewriteHandle(def, h, helperInternal, targetType);
        }
        if (value instanceof ConstantDynamic cd) {
            Handle bsm = rewriteHandle(def, cd.getBootstrapMethod(), helperInternal, targetType);
            Object[] args = new Object[cd.getBootstrapMethodArgumentCount()];
            for (int i = 0; i < args.length; i++) {
                args[i] = rewriteConstant(def, cd.getBootstrapMethodArgument(i), helperInternal, targetType,
                        targetInternalName);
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

    private static Handle rewriteHandle(MixinDefinition def, Handle handle, String helperInternal, Type targetType) {
        if (handle == null || !handle.getOwner().equals(def.mixinInternalName)) {
            return handle;
        }
        MethodNode own = def.methods.get(MixinDefinition.methodKey(handle.getName(), handle.getDesc()));
        if (own == null) {
            return handle;
        }
        boolean isStatic = (own.access & ACC_STATIC) != 0;
        String desc = isStatic ? handle.getDesc() : AsmUtil.prependArgument(handle.getDesc(), targetType);
        return new Handle(H_INVOKESTATIC, helperInternal, handle.getName(), desc, false);
    }
}
