package io.mikaple.mixti.internal;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;

import java.util.List;

/** Lightweight dataflow interpreter that preserves exact reference types for local capture. */
final class LocalTypeInterpreter extends BasicInterpreter {
    LocalTypeInterpreter() {
        super(Opcodes.ASM9);
    }

    @Override
    public BasicValue newValue(Type type) {
        if (type == null) return BasicValue.UNINITIALIZED_VALUE;
        if (type.getSort() == Type.VOID) return null;
        if (type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY) {
            return new BasicValue(type);
        }
        return super.newValue(type);
    }

    @Override
    public BasicValue newOperation(AbstractInsnNode insn) throws org.objectweb.asm.tree.analysis.AnalyzerException {
        switch (insn.getOpcode()) {
            case Opcodes.ACONST_NULL:
                return new BasicValue(Type.getType(Object.class));
            case Opcodes.NEW:
                return newValue(Type.getObjectType(((TypeInsnNode) insn).desc));
            case Opcodes.GETSTATIC:
                return newValue(Type.getType(((FieldInsnNode) insn).desc));
            case Opcodes.LDC: {
                Object cst = ((LdcInsnNode) insn).cst;
                if (cst instanceof Type t) return new BasicValue(Type.getType(Class.class));
                if (cst instanceof String) return new BasicValue(Type.getType(String.class));
                if (cst instanceof Integer) return BasicValue.INT_VALUE;
                if (cst instanceof Long) return BasicValue.LONG_VALUE;
                if (cst instanceof Float) return BasicValue.FLOAT_VALUE;
                if (cst instanceof Double) return BasicValue.DOUBLE_VALUE;
                return new BasicValue(Type.getType(Object.class));
            }
            default:
                return super.newOperation(insn);
        }
    }

    private static Type typeFromInternal(String desc) {
        return desc.startsWith("[") ? Type.getType(desc) : Type.getObjectType(desc);
    }

    @Override
    public BasicValue copyOperation(AbstractInsnNode insn, BasicValue value) {
        if (insn.getOpcode() == Opcodes.CHECKCAST) {
            return newValue(typeFromInternal(((TypeInsnNode) insn).desc));
        }
        return value;
    }

    @Override
    public BasicValue unaryOperation(AbstractInsnNode insn, BasicValue value)
            throws org.objectweb.asm.tree.analysis.AnalyzerException {
        switch (insn.getOpcode()) {
            case Opcodes.GETFIELD:
                return newValue(Type.getType(((FieldInsnNode) insn).desc));
            case Opcodes.NEWARRAY: {
                int type = ((org.objectweb.asm.tree.IntInsnNode) insn).operand;
                String desc = switch (type) {
                    case Opcodes.T_BOOLEAN -> "[Z";
                    case Opcodes.T_CHAR -> "[C";
                    case Opcodes.T_BYTE -> "[B";
                    case Opcodes.T_SHORT -> "[S";
                    case Opcodes.T_INT -> "[I";
                    case Opcodes.T_FLOAT -> "[F";
                    case Opcodes.T_LONG -> "[J";
                    case Opcodes.T_DOUBLE -> "[D";
                    default -> "[Ljava/lang/Object;";
                };
                return new BasicValue(Type.getType(desc));
            }
            case Opcodes.ANEWARRAY:
                return new BasicValue(Type.getType("[L" + ((TypeInsnNode) insn).desc + ";"));
            case Opcodes.CHECKCAST:
                return newValue(typeFromInternal(((TypeInsnNode) insn).desc));
            default:
                return super.unaryOperation(insn, value);
        }
    }

    @Override
    public BasicValue binaryOperation(AbstractInsnNode insn, BasicValue value1, BasicValue value2)
            throws org.objectweb.asm.tree.analysis.AnalyzerException {
        if (insn.getOpcode() == Opcodes.AALOAD) {
            Type t = value1.getType();
            if (t != null && t.getSort() == Type.ARRAY) {
                return newValue(t.getElementType());
            }
            return newValue(Type.getType(Object.class));
        }
        return super.binaryOperation(insn, value1, value2);
    }

    @Override
    public BasicValue naryOperation(AbstractInsnNode insn, List<? extends BasicValue> values)
            throws org.objectweb.asm.tree.analysis.AnalyzerException {
        if (insn instanceof MethodInsnNode m) {
            return newValue(Type.getReturnType(m.desc));
        }
        if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode indy) {
            return newValue(Type.getReturnType(indy.desc));
        }
        return super.naryOperation(insn, values);
    }

    @Override
    public BasicValue merge(BasicValue v1, BasicValue v2) {
        if (v1 == null) return v2;
        if (v2 == null) return v1;
        if (v1 == BasicValue.UNINITIALIZED_VALUE) return v2;
        if (v2 == BasicValue.UNINITIALIZED_VALUE) return v1;
        if (v1.equals(v2)) return v1;
        Type t1 = v1.getType();
        Type t2 = v2.getType();
        if (t1 == null || t2 == null) return BasicValue.UNINITIALIZED_VALUE;
        if ((t1.getSort() == Type.OBJECT || t1.getSort() == Type.ARRAY)
                && (t2.getSort() == Type.OBJECT || t2.getSort() == Type.ARRAY)) {
            return new BasicValue(Type.getType(Object.class));
        }
        return BasicValue.UNINITIALIZED_VALUE;
    }
}
