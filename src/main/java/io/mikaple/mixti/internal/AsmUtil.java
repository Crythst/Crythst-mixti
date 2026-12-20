package io.mikaple.mixti.internal;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Shared ASM helpers. */
public final class AsmUtil implements Opcodes {
    public static final Type OBJECT_TYPE = Type.getType("Ljava/lang/Object;");
    public static final String OBJECT = "java/lang/Object";
    public static final String STRING = "java/lang/String";
    public static final String CLASS = "java/lang/Class";
    public static final String SPONGE_CI = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
    public static final String SPONGE_CIR = "org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable";
    public static final String OUR_CI = "io/mikaple/mixti/callback/CallbackInfo";
    public static final String OUR_CIR = "io/mikaple/mixti/callback/CallbackInfoReturnable";

    /** Rewrites Sponge callback types in a method descriptor to Mixti's callbacks. */
    public static String remapCallbacks(String desc) {
        if (desc == null || desc.indexOf("org/spongepowered/asm/mixin/injection/callback/") < 0) {
            return desc;
        }
        return desc
                .replace("L" + SPONGE_CIR + ";", "L" + OUR_CIR + ";")
                .replace("L" + SPONGE_CI + ";", "L" + OUR_CI + ";");
    }

    public static String remapCallbackOwner(String owner) {
        if (SPONGE_CIR.equals(owner)) {
            return OUR_CIR;
        }
        if (SPONGE_CI.equals(owner)) {
            return OUR_CI;
        }
        return owner;
    }

    private AsmUtil() {
    }

    public static void pushInt(InsnList insns, int value) {
        if (value >= -1 && value <= 5) {
            insns.add(new InsnNode(ICONST_0 + value));
        } else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
            insns.add(new IntInsnNode(BIPUSH, value));
        } else if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
            insns.add(new IntInsnNode(SIPUSH, value));
        } else {
            insns.add(new LdcInsnNode(value));
        }
    }

    public static void pushBoolean(InsnList insns, boolean value) {
        insns.add(new InsnNode(value ? ICONST_1 : ICONST_0));
    }

    public static void pushDefault(InsnList insns, Type type) {
        switch (type.getSort()) {
            case Type.BOOLEAN:
            case Type.BYTE:
            case Type.CHAR:
            case Type.SHORT:
            case Type.INT:
                insns.add(new InsnNode(ICONST_0));
                break;
            case Type.LONG:
                insns.add(new InsnNode(LCONST_0));
                break;
            case Type.FLOAT:
                insns.add(new InsnNode(FCONST_0));
                break;
            case Type.DOUBLE:
                insns.add(new InsnNode(DCONST_0));
                break;
            default:
                insns.add(new InsnNode(ACONST_NULL));
        }
    }

    public static String boxInternalName(Type type) {
        return switch (type.getSort()) {
            case Type.BOOLEAN -> "java/lang/Boolean";
            case Type.BYTE -> "java/lang/Byte";
            case Type.CHAR -> "java/lang/Character";
            case Type.SHORT -> "java/lang/Short";
            case Type.INT -> "java/lang/Integer";
            case Type.LONG -> "java/lang/Long";
            case Type.FLOAT -> "java/lang/Float";
            case Type.DOUBLE -> "java/lang/Double";
            default -> null;
        };
    }

    public static String unboxMethodName(Type type) {
        return switch (type.getSort()) {
            case Type.BOOLEAN -> "booleanValue";
            case Type.BYTE -> "byteValue";
            case Type.CHAR -> "charValue";
            case Type.SHORT -> "shortValue";
            case Type.INT -> "intValue";
            case Type.LONG -> "longValue";
            case Type.FLOAT -> "floatValue";
            case Type.DOUBLE -> "doubleValue";
            default -> null;
        };
    }

    /** Pushes the boxed form of a primitive on top of the stack (no-op for references). */
    public static void box(InsnList insns, Type type) {
        String wrapper = boxInternalName(type);
        if (wrapper != null) {
            insns.add(new MethodInsnNode(INVOKESTATIC, wrapper, "valueOf",
                    Type.getMethodDescriptor(Type.getObjectType(wrapper), type), false));
        }
    }

    /** Converts an Object on top of the stack to {@code type}. */
    public static void unbox(InsnList insns, Type type) {
        switch (type.getSort()) {
            case Type.BOOLEAN:
            case Type.BYTE:
            case Type.CHAR:
            case Type.SHORT:
            case Type.INT:
            case Type.LONG:
            case Type.FLOAT:
            case Type.DOUBLE: {
                String wrapper = boxInternalName(type);
                insns.add(new TypeInsnNode(CHECKCAST, wrapper));
                insns.add(new MethodInsnNode(INVOKEVIRTUAL, wrapper, unboxMethodName(type),
                        Type.getMethodDescriptor(type), false));
                break;
            }
            case Type.ARRAY:
            case Type.OBJECT:
                if (!"java/lang/Object".equals(type.getInternalName())) {
                    insns.add(new TypeInsnNode(CHECKCAST, type.getInternalName()));
                }
                break;
            default:
                throw new IllegalArgumentException("Cannot unbox " + type);
        }
    }

    public static void pushBoxedDefault(InsnList insns, Type type) {
        pushDefault(insns, type);
        box(insns, type);
    }

    public static void load(InsnList insns, Type type, int slot) {
        int opcode;
        switch (type.getSort()) {
            case Type.BOOLEAN:
            case Type.BYTE:
            case Type.CHAR:
            case Type.SHORT:
            case Type.INT:
                opcode = ILOAD;
                break;
            case Type.LONG:
                opcode = LLOAD;
                break;
            case Type.FLOAT:
                opcode = FLOAD;
                break;
            case Type.DOUBLE:
                opcode = DLOAD;
                break;
            default:
                opcode = ALOAD;
        }
        insns.add(new VarInsnNode(opcode, slot));
    }

    public static void store(InsnList insns, Type type, int slot) {
        int opcode;
        switch (type.getSort()) {
            case Type.BOOLEAN:
            case Type.BYTE:
            case Type.CHAR:
            case Type.SHORT:
            case Type.INT:
                opcode = ISTORE;
                break;
            case Type.LONG:
                opcode = LSTORE;
                break;
            case Type.FLOAT:
                opcode = FSTORE;
                break;
            case Type.DOUBLE:
                opcode = DSTORE;
                break;
            default:
                opcode = ASTORE;
        }
        insns.add(new VarInsnNode(opcode, slot));
    }

    public static int returnOpcode(Type type) {
        return switch (type.getSort()) {
            case Type.VOID -> RETURN;
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> IRETURN;
            case Type.LONG -> LRETURN;
            case Type.FLOAT -> FRETURN;
            case Type.DOUBLE -> DRETURN;
            default -> ARETURN;
        };
    }

    public static void pushReturn(InsnList insns, Type type, boolean withValue) {
        if (withValue) {
            insns.add(new InsnNode(returnOpcode(type)));
        } else {
            insns.add(new InsnNode(RETURN));
        }
    }

    public static void invokeStatic(InsnList insns, String owner, String name, String desc) {
        insns.add(new MethodInsnNode(INVOKESTATIC, owner, name, desc, false));
    }

    public static void invokeVirtual(InsnList insns, String owner, String name, String desc) {
        insns.add(new MethodInsnNode(INVOKEVIRTUAL, owner, name, desc, false));
    }

    public static void invokeSpecial(InsnList insns, String owner, String name, String desc) {
        insns.add(new MethodInsnNode(INVOKESPECIAL, owner, name, desc, false));
    }

    public static String prependArgument(String desc, Type first) {
        return "(" + first.getDescriptor() + desc.substring(1);
    }

    public static int newLocal(Type type, int[] nextLocal) {
        int slot = nextLocal[0];
        nextLocal[0] += type.getSize();
        return slot;
    }

    public static InsnList list(AbstractInsnNode... nodes) {
        InsnList list = new InsnList();
        for (AbstractInsnNode node : nodes) {
            if (node != null) {
                list.add(node);
            }
        }
        return list;
    }

    /** ClassWriter that uses the target ClassLoader for frame computation and falls back to Object. */
    public static final class SafeClassWriter extends ClassWriter {
        private final ClassLoader loader;
        private final java.util.Map<String, TypeInfo> infoCache = new java.util.HashMap<>();

        public SafeClassWriter(ClassLoader loader, int flags) {
            super(flags);
            this.loader = loader;
        }

        private record TypeInfo(String name, String superName, java.util.List<String> interfaces, boolean isInterface) {
        }

        private TypeInfo info(String internalName) {
            if (infoCache.containsKey(internalName)) {
                return infoCache.get(internalName);
            }
            TypeInfo info = null;
            String resource = internalName + ".class";
            try (java.io.InputStream in = loader == null
                    ? ClassLoader.getSystemResourceAsStream(resource)
                    : loader.getResourceAsStream(resource)) {
                if (in != null) {
                    org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(in);
                    org.objectweb.asm.Opcodes.class.getName(); // keep opcodes linked
                    info = new TypeInfo(reader.getClassName(), reader.getSuperName(),
                            java.util.Arrays.asList(reader.getInterfaces()),
                            (reader.getAccess() & Opcodes.ACC_INTERFACE) != 0);
                }
            } catch (Throwable ignored) {
            }
            infoCache.put(internalName, info);
            return info;
        }

        private boolean isAssignableFrom(String target, String source) {
            if (target.equals(source)) return true;
            if (OBJECT.equals(target)) return true;
            if (source == null) return false;
            TypeInfo info = info(source);
            if (info == null) return false;
            for (String iface : info.interfaces()) {
                if (isAssignableFrom(target, iface)) return true;
            }
            return info.superName() != null && isAssignableFrom(target, info.superName());
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            if (type1 == null || type2 == null) return OBJECT;
            if (type1.equals(type2)) return type1;
            if (type1.startsWith("[") || type2.startsWith("[")) {
                return OBJECT;
            }
            if (isAssignableFrom(type1, type2)) return type1;
            if (isAssignableFrom(type2, type1)) return type2;
            TypeInfo info1 = info(type1);
            TypeInfo info2 = info(type2);
            if (info1 == null || info2 == null || info1.isInterface() || info2.isInterface()) {
                return OBJECT;
            }
            String current = info1.superName();
            while (current != null) {
                if (isAssignableFrom(current, type2)) {
                    return current;
                }
                TypeInfo info = info(current);
                current = info == null ? null : info.superName();
            }
            return OBJECT;
        }
    }
}
