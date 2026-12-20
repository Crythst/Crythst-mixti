package io.mikaple.mixti.internal;

import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Parsed, bytecode-only description of a {@code @Mixti} / MixinExtras mixin. */
public final class MixinDefinition {
    public String mixinInternalName;
    public byte[] bytes;
    public ClassNode classNode;
    public int priority = 1000;
    public boolean isInterface;
    public final List<String> targets = new ArrayList<>();
    public final Map<String, FieldNode> shadowFields = new LinkedHashMap<>();
    public final Map<String, FieldNode> ownFields = new LinkedHashMap<>();
    public final Map<String, MethodNode> methods = new LinkedHashMap<>();
    public final Map<String, MethodNode> shadowMethods = new LinkedHashMap<>();
    public final Map<String, HandlerInfo> handlers = new LinkedHashMap<>();
    public final List<InjectionSpec> injections = new ArrayList<>();
    public final List<AccessorSpec> accessors = new ArrayList<>();
    public final Map<String, ExpressionDefinition> expressionDefinitions = new LinkedHashMap<>();
    public final java.util.Set<String> overwriteMethods = new java.util.LinkedHashSet<>();
    public boolean hasConstructorInit;

    public enum Kind {
        INJECT,
        REDIRECT,
        OVERWRITE,
        WRAP_OPERATION,
        WRAP_WITH_CONDITION,
        MODIFY_EXPRESSION_VALUE,
        MODIFY_RETURN_VALUE,
        MODIFY_RECEIVER,
        MODIFY_VARIABLE,
        MODIFY_ARG,
        MODIFY_ARGS,
        MODIFY_CONSTANT,
        WRAP_METHOD
    }

    public enum AccessorKind {
        FIELD,
        METHOD
    }

    public static final class LocalSugar {
        public boolean argsOnly;
        public int ordinal = -1;
        public int index = -1;
        public List<String> names = List.of();
        public Type explicitType;
    }

    public static final class ShareSugar {
        public String value;
        public String namespace = "";
    }

    public static final class ExpressionDefinition {
        public String id;
        public final List<Type> types = new ArrayList<>();
        public final List<String> fields = new ArrayList<>();
        public final List<LocalSugar> locals = new ArrayList<>();
        public final List<String> methods = new ArrayList<>();
    }

    public static final class HandlerInfo {
        public String key;
        public String name;
        public String desc;
        public boolean isStatic;
        public int access;
        public MethodNode node;
        public final List<String> expressions = new ArrayList<>();
        public final Map<Integer, LocalSugar> localSugars = new LinkedHashMap<>();
        public final Map<Integer, Type> genericParamTypes = new LinkedHashMap<>();
        public final Map<Integer, ShareSugar> shareSugars = new LinkedHashMap<>();
        public final Map<Integer, Boolean> cancellableParams = new LinkedHashMap<>();

        public Type[] argTypes() {
            return Type.getArgumentTypes(desc);
        }

        public Type returnType() {
            return Type.getReturnType(desc);
        }
    }

    public static final class ConstantSpec {
        public boolean nullValue;
        public int intValue;
        public float floatValue;
        public long longValue;
        public double doubleValue;
        public String stringValue;
        public Type classValue;
        public int ordinal = -1;
        public boolean hasInt;
        public boolean hasFloat;
        public boolean hasLong;
        public boolean hasDouble;
        public boolean hasString;
        public boolean hasClass;
    }

    public static final class AtSpec {
        public String value;
        public String target = "";
        public String shift = "BEFORE";
        public int ordinal = -1;
        public int by;
        public String id = "";
        public String slice = "";
        public String[] args = new String[0];
        public int opcode = -1;
        public ConstantSpec constant;
        public SliceSpec sliceSpec;

        public static final class SliceSpec {
            public AtSpec from = new AtSpec();
            public AtSpec to = new AtSpec();
        }
    }

    public static final class InjectionSpec {
        public Kind kind;
        public List<String> methods = new ArrayList<>();
        public List<AtSpec> ats = new ArrayList<>();
        public HandlerInfo handler;
        public boolean cancellable;
        public boolean localCapture;
        public int index = -1;
        public boolean argsOnly;
        public int ordinal = -1;
        public List<String> names = List.of();
        public List<ConstantSpec> constants = new ArrayList<>();
        public int order = 1000;
        public boolean require = true;
        public String annotationDesc;
    }

    public static final class AccessorSpec {
        public AccessorKind kind;
        public String methodName;
        public String methodDesc;
        public boolean methodStatic;
        public String targetName;
        public String helperName;
        public String helperDesc;
    }

    public static String methodKey(String name, String desc) {
        return name + desc;
    }

    public static String methodKey(MethodNode node) {
        return node.name + node.desc;
    }

    public static String fieldKey(String name) {
        return name;
    }
}
