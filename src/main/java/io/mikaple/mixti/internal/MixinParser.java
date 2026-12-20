package io.mikaple.mixti.internal;

import io.mikaple.mixti.MixtiException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.List;

/** Reads mixin metadata directly from class bytes with ASM. */
public final class MixinParser implements Opcodes {
    private static final String MIXTI = "Lio/mikaple/mixti/Mixti;";
    private static final String MIXIN = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final String INJECT = "Lio/mikaple/mixti/Inject;";
    private static final String REDIRECT = "Lio/mikaple/mixti/Redirect;";
    private static final String OVERWRITE = "Lio/mikaple/mixti/Overwrite;";
    private static final String SHADOW = "Lio/mikaple/mixti/Shadow;";
    private static final String UNIQUE = "Lio/mikaple/mixti/Unique;";
    private static final String ACCESSOR = "Lio/mikaple/mixti/Accessor;";
    private static final String INVOKER = "Lio/mikaple/mixti/Invoker;";
    private static final String AT_OURS = "Lio/mikaple/mixti/At;";

    private static final String SPONGE_MIXIN = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final String SPONGE_INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
    private static final String SPONGE_REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
    private static final String SPONGE_OVERWRITE = "Lorg/spongepowered/asm/mixin/Overwrite;";
    private static final String SPONGE_SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";
    private static final String SPONGE_UNIQUE = "Lorg/spongepowered/asm/mixin/Unique;";
    private static final String SPONGE_ACCESSOR = "Lorg/spongepowered/asm/mixin/gen/Accessor;";
    private static final String SPONGE_INVOKER = "Lorg/spongepowered/asm/mixin/gen/Invoker;";
    private static final String SPONGE_AT = "Lorg/spongepowered/asm/mixin/injection/At;";
    private static final String SPONGE_MODIFY_VARIABLE = "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;";
    private static final String SPONGE_MODIFY_ARG = "Lorg/spongepowered/asm/mixin/injection/ModifyArg;";
    private static final String SPONGE_MODIFY_ARGS = "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;";
    private static final String SPONGE_MODIFY_CONSTANT = "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;";
    private static final String SPONGE_CONSTANT = "Lorg/spongepowered/asm/mixin/injection/Constant;";

    private static final String MIXIN_EXTRAS_WRAP_OPERATION =
            "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
    private static final String MIXIN_EXTRAS_MODIFY_EXPRESSION =
            "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;";
    private static final String MIXIN_EXTRAS_MODIFY_RETURN =
            "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;";
    private static final String MIXIN_EXTRAS_MODIFY_RECEIVER =
            "Lcom/llamalad7/mixinextras/injector/ModifyReceiver;";
    private static final String MIXIN_EXTRAS_WRAP_CONDITION_V1 =
            "Lcom/llamalad7/mixinextras/injector/WrapWithCondition;";
    private static final String MIXIN_EXTRAS_WRAP_CONDITION_V2 =
            "Lcom/llamalad7/mixinextras/injector/v2/WrapWithCondition;";
    private static final String MIXIN_EXTRAS_WRAP_METHOD =
            "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;";
    private static final String SUGAR_LOCAL = "Lcom/llamalad7/mixinextras/sugar/Local;";
    private static final String SUGAR_SHARE = "Lcom/llamalad7/mixinextras/sugar/Share;";
    private static final String SUGAR_CANCELLABLE = "Lcom/llamalad7/mixinextras/sugar/Cancellable;";
    private static final String MIXIN_EXTRAS_EXPRESSION =
            "Lcom/llamalad7/mixinextras/expression/Expression;";
    private static final String MIXIN_EXTRAS_DEFINITION =
            "Lcom/llamalad7/mixinextras/expression/Definition;";
    private static final String MIXIN_EXTRAS_DEFINITIONS =
            "Lcom/llamalad7/mixinextras/expression/Definitions;";

    private MixinParser() {
    }

    public static MixinDefinition parse(String expectedInternalName, byte[] bytes) {
        ClassNode classNode = new ClassNode();
        new ClassReader(bytes).accept(classNode, 0);
        MixinDefinition def = new MixinDefinition();
        def.mixinInternalName = classNode.name;
        if (expectedInternalName != null && !expectedInternalName.equals(def.mixinInternalName)) {
            throw new MixtiException("Mixin class name mismatch: expected " + expectedInternalName
                    + " but class file declares " + def.mixinInternalName);
        }
        def.bytes = bytes;
        def.classNode = classNode;
        def.isInterface = (classNode.access & ACC_INTERFACE) != 0;

        AnnotationNode targetAnn = findAnnotationBoth(classNode.visibleAnnotations, classNode.invisibleAnnotations, MIXTI);
        if (targetAnn == null) {
            targetAnn = findAnnotationBoth(classNode.visibleAnnotations, classNode.invisibleAnnotations, MIXIN);
        }
        if (targetAnn == null) {
            throw new MixtiException("Class " + def.mixinInternalName.replace('/', '.')
                    + " is not annotated with @Mixti");
        }
        def.priority = intValue(targetAnn, "priority", 1000);
        for (Type t : classValues(targetAnn, "value")) {
            addTarget(def, t.getInternalName());
        }
        for (String raw : stringValues(targetAnn, "targets")) {
            addTarget(def, raw.replace('.', '/'));
        }
        if (def.targets.isEmpty()) {
            throw new MixtiException("@Mixti on " + def.mixinInternalName.replace('/', '.')
                    + " does not declare any target class");
        }

        parseExpressionDefinitions(def, classNode.visibleAnnotations);
        parseExpressionDefinitions(def, classNode.invisibleAnnotations);

        for (FieldNode field : classNode.fields) {
            boolean shadow = hasAnnotation(field.visibleAnnotations, SHADOW)
                    || hasAnnotation(field.visibleAnnotations, SPONGE_SHADOW)
                    || hasAnnotation(field.invisibleAnnotations, SHADOW)
                    || hasAnnotation(field.invisibleAnnotations, SPONGE_SHADOW);
            if (shadow) {
                def.shadowFields.put(field.name, field);
            } else {
                def.ownFields.put(field.name, field);
            }
        }

        for (MethodNode method : classNode.methods) {
            String key = MixinDefinition.methodKey(method);
            def.methods.put(key, method);
            boolean isStatic = (method.access & ACC_STATIC) != 0;
            if (hasAnnotation(method.visibleAnnotations, SHADOW)
                    || hasAnnotation(method.visibleAnnotations, SPONGE_SHADOW)
                    || hasAnnotation(method.invisibleAnnotations, SHADOW)
                    || hasAnnotation(method.invisibleAnnotations, SPONGE_SHADOW)) {
                def.shadowMethods.put(key, method);
            }
            MixinDefinition.HandlerInfo handler = parseHandler(def, method, key, isStatic);
            if (handler != null) {
                def.handlers.put(key, handler);
            }

            AnnotationNode accessor = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, ACCESSOR);
            if (accessor == null) accessor = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, SPONGE_ACCESSOR);
            if (accessor != null) {
                def.accessors.add(parseAccessor(def, method, MixinDefinition.AccessorKind.FIELD, accessor));
            }
            AnnotationNode invoker = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, INVOKER);
            if (invoker == null) invoker = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, SPONGE_INVOKER);
            if (invoker != null) {
                def.accessors.add(parseAccessor(def, method, MixinDefinition.AccessorKind.METHOD, invoker));
            }

            // Core + Sponge injection annotations
            AnnotationNode ann = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, INJECT);
            if (ann != null) {
                MixinDefinition.InjectionSpec spec = new MixinDefinition.InjectionSpec();
                spec.kind = MixinDefinition.Kind.INJECT;
                spec.annotationDesc = INJECT;
                spec.methods = stringValues(ann, "method");
                AnnotationNode at = annotationValue(ann, "at");
                spec.ats.add(parseAt(at, AT_OURS));
                spec.cancellable = booleanValue(ann, "cancellable", false);
                spec.handler = handler;
                spec.require = booleanValue(ann, "require", true);
                def.injections.add(spec);
            }
            ann = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, SPONGE_INJECT);
            if (ann != null) {
                MixinDefinition.InjectionSpec spec = new MixinDefinition.InjectionSpec();
                spec.kind = MixinDefinition.Kind.INJECT;
                spec.annotationDesc = SPONGE_INJECT;
                spec.methods = stringValues(ann, "method");
                for (AnnotationNode at : annotationValues(ann, "at")) {
                    spec.ats.add(parseAt(at, SPONGE_AT));
                }
                spec.cancellable = booleanValue(ann, "cancellable", false);
                Object localsVal = value(ann, "locals");
                spec.localCapture = containsCapture(localsVal);
                spec.handler = handler;
                attachSlices(ann, spec);
                spec.require = booleanValue(ann, "require", true);
                def.injections.add(spec);
            }

            ann = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, REDIRECT);
            if (ann != null) {
                MixinDefinition.InjectionSpec spec = new MixinDefinition.InjectionSpec();
                spec.kind = MixinDefinition.Kind.REDIRECT;
                spec.annotationDesc = REDIRECT;
                spec.methods = stringValues(ann, "method");
                spec.ats.add(parseAt(annotationValue(ann, "at"), AT_OURS));
                spec.handler = handler;
                spec.require = booleanValue(ann, "require", true);
                def.injections.add(spec);
            }
            ann = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, SPONGE_REDIRECT);
            if (ann != null) {
                MixinDefinition.InjectionSpec spec = new MixinDefinition.InjectionSpec();
                spec.kind = MixinDefinition.Kind.REDIRECT;
                spec.annotationDesc = SPONGE_REDIRECT;
                spec.methods = stringValues(ann, "method");
                spec.ats.add(parseAt(firstAnnotationValue(ann, "at"), SPONGE_AT));
                spec.handler = handler;
                attachSlices(ann, spec);
                spec.require = booleanValue(ann, "require", true);
                def.injections.add(spec);
            }

            ann = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, OVERWRITE);
            if (ann == null) ann = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, SPONGE_OVERWRITE);
            if (ann != null) {
                def.overwriteMethods.add(key);
                MixinDefinition.InjectionSpec spec = new MixinDefinition.InjectionSpec();
                spec.kind = MixinDefinition.Kind.OVERWRITE;
                spec.annotationDesc = OVERWRITE;
                spec.methods = stringValues(ann, "method");
                spec.handler = handler;
                spec.require = booleanValue(ann, "require", true);
                def.injections.add(spec);
            }

            addMixinExtras(def, method, handler, MIXIN_EXTRAS_WRAP_OPERATION,
                    MixinDefinition.Kind.WRAP_OPERATION, true, false);
            addMixinExtras(def, method, handler, MIXIN_EXTRAS_MODIFY_EXPRESSION,
                    MixinDefinition.Kind.MODIFY_EXPRESSION_VALUE, true, false);
            addMixinExtras(def, method, handler, MIXIN_EXTRAS_MODIFY_RETURN,
                    MixinDefinition.Kind.MODIFY_RETURN_VALUE, true, true);
            addMixinExtras(def, method, handler, MIXIN_EXTRAS_MODIFY_RECEIVER,
                    MixinDefinition.Kind.MODIFY_RECEIVER, true, false);
            addMixinExtras(def, method, handler, MIXIN_EXTRAS_WRAP_CONDITION_V1,
                    MixinDefinition.Kind.WRAP_WITH_CONDITION, true, false);
            addMixinExtras(def, method, handler, MIXIN_EXTRAS_WRAP_CONDITION_V2,
                    MixinDefinition.Kind.WRAP_WITH_CONDITION, true, false);
            addMixinExtras(def, method, handler, MIXIN_EXTRAS_WRAP_METHOD,
                    MixinDefinition.Kind.WRAP_METHOD, false, false);

            ann = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, SPONGE_MODIFY_VARIABLE);
            if (ann != null) {
                MixinDefinition.InjectionSpec spec = new MixinDefinition.InjectionSpec();
                spec.kind = MixinDefinition.Kind.MODIFY_VARIABLE;
                spec.annotationDesc = SPONGE_MODIFY_VARIABLE;
                spec.methods = stringValues(ann, "method");
                for (AnnotationNode at : annotationValues(ann, "at")) {
                    spec.ats.add(parseAt(at, SPONGE_AT));
                }
                spec.index = intValue(ann, "index", -1);
                spec.ordinal = intValue(ann, "ordinal", -1);
                spec.argsOnly = booleanValue(ann, "argsOnly", false);
                spec.names = stringValues(ann, "name");
                spec.handler = handler;
                attachSlices(ann, spec);
                spec.require = booleanValue(ann, "require", true);
                def.injections.add(spec);
            }
            ann = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, SPONGE_MODIFY_ARG);
            if (ann != null) {
                MixinDefinition.InjectionSpec spec = new MixinDefinition.InjectionSpec();
                spec.kind = MixinDefinition.Kind.MODIFY_ARG;
                spec.annotationDesc = SPONGE_MODIFY_ARG;
                spec.methods = stringValues(ann, "method");
                spec.ats.add(parseAt(firstAnnotationValue(ann, "at"), SPONGE_AT));
                spec.index = intValue(ann, "index", -1);
                spec.handler = handler;
                attachSlices(ann, spec);
                spec.require = booleanValue(ann, "require", true);
                def.injections.add(spec);
            }
            ann = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, SPONGE_MODIFY_ARGS);
            if (ann != null) {
                MixinDefinition.InjectionSpec spec = new MixinDefinition.InjectionSpec();
                spec.kind = MixinDefinition.Kind.MODIFY_ARGS;
                spec.annotationDesc = SPONGE_MODIFY_ARGS;
                spec.methods = stringValues(ann, "method");
                spec.ats.add(parseAt(firstAnnotationValue(ann, "at"), SPONGE_AT));
                spec.handler = handler;
                spec.require = booleanValue(ann, "require", true);
                def.injections.add(spec);
            }
            ann = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, SPONGE_MODIFY_CONSTANT);
            if (ann != null) {
                MixinDefinition.InjectionSpec spec = new MixinDefinition.InjectionSpec();
                spec.kind = MixinDefinition.Kind.MODIFY_CONSTANT;
                spec.annotationDesc = SPONGE_MODIFY_CONSTANT;
                spec.methods = stringValues(ann, "method");
                for (AnnotationNode c : annotationValues(ann, "constant")) {
                    spec.constants.add(parseConstant(c));
                }
                spec.handler = handler;
                attachSlices(ann, spec);
                spec.require = booleanValue(ann, "require", true);
                def.injections.add(spec);
            }
        }
        def.hasConstructorInit = hasConstructorInit(classNode);
        return def;
    }

    private static boolean hasConstructorInit(ClassNode classNode) {
        for (MethodNode m : classNode.methods) {
            if (!m.name.equals("<init>") || m.instructions == null) continue;
            boolean afterSuper = false;
            boolean writesOwnField = false;
            for (org.objectweb.asm.tree.AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (!afterSuper) {
                    if (insn instanceof org.objectweb.asm.tree.MethodInsnNode mi
                            && mi.getOpcode() == INVOKESPECIAL && mi.name.equals("<init>")) {
                        afterSuper = true;
                    }
                    continue;
                }
                if (insn.getOpcode() == RETURN || insn.getOpcode() == ATHROW) break;
                if (insn instanceof org.objectweb.asm.tree.FieldInsnNode f
                        && (f.getOpcode() == PUTFIELD || f.getOpcode() == PUTSTATIC)) {
                    writesOwnField = true;
                }
            }
            if (writesOwnField) return true;
        }
        return false;
    }

    private static void addMixinExtras(MixinDefinition def, MethodNode method,
                                       MixinDefinition.HandlerInfo handler, String desc,
                                       MixinDefinition.Kind kind, boolean needsAt, boolean defaultReturn) {
        AnnotationNode ann = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations, desc);
        if (ann == null) {
            return;
        }
        MixinDefinition.InjectionSpec spec = new MixinDefinition.InjectionSpec();
        spec.kind = kind;
        spec.annotationDesc = desc;
        spec.methods = stringValues(ann, "method");
        if (needsAt) {
            for (AnnotationNode at : annotationValues(ann, "at")) {
                spec.ats.add(parseAt(at, SPONGE_AT));
            }
            if (spec.ats.isEmpty() && defaultReturn) {
                MixinDefinition.AtSpec at = new MixinDefinition.AtSpec();
                at.value = "RETURN";
                spec.ats.add(at);
            }
        }
        spec.order = intValue(ann, "order", 1000);
        spec.handler = handler;
        attachSlices(ann, spec);
        spec.require = booleanValue(ann, "require", true);
        def.injections.add(spec);
    }

    private static MixinDefinition.AccessorSpec parseAccessor(MixinDefinition def, MethodNode method,
                                                               MixinDefinition.AccessorKind kind,
                                                               AnnotationNode annotation) {
        MixinDefinition.AccessorSpec spec = new MixinDefinition.AccessorSpec();
        spec.kind = kind;
        spec.methodName = method.name;
        spec.methodDesc = method.desc;
        spec.methodStatic = (method.access & ACC_STATIC) != 0;
        String value = stringValue(annotation, "value", "");
        if (value.isEmpty()) {
            if (kind == MixinDefinition.AccessorKind.FIELD) {
                String n = method.name;
                if (n.startsWith("get") && n.length() > 3) {
                    value = decapitalize(n.substring(3));
                } else if (n.startsWith("is") && n.length() > 2) {
                    value = decapitalize(n.substring(2));
                } else if (n.startsWith("set") && n.length() > 3) {
                    value = decapitalize(n.substring(3));
                } else {
                    value = n;
                }
            } else {
                value = method.name;
            }
        }
        spec.targetName = value;
        return spec;
    }

    private static String decapitalize(String s) {
        if (s.isEmpty()) return s;
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    private static MixinDefinition.HandlerInfo parseHandler(MixinDefinition def, MethodNode method,
                                                            String key, boolean isStatic) {
        MixinDefinition.HandlerInfo info = new MixinDefinition.HandlerInfo();
        info.key = key;
        info.name = method.name;
        info.desc = method.desc;
        info.isStatic = isStatic;
        info.access = method.access;
        info.node = method;
        parseGenericParameterTypes(method, info.genericParamTypes);
        AnnotationNode exprAnn = findAnnotationBoth(method.visibleAnnotations, method.invisibleAnnotations,
                MIXIN_EXTRAS_EXPRESSION);
        if (exprAnn != null) {
            info.expressions.addAll(stringValues(exprAnn, "value"));
        }
        parseExpressionDefinitions(def, method.visibleAnnotations);
        parseExpressionDefinitions(def, method.invisibleAnnotations);
        Type[] args = Type.getArgumentTypes(method.desc);
        for (int i = 0; i < args.length; i++) {
            AnnotationNode local = paramAnnotation(method, i, SUGAR_LOCAL);
            if (local != null) {
                info.localSugars.put(i, parseLocalSugar(local));
                continue;
            }
            AnnotationNode share = paramAnnotation(method, i, SUGAR_SHARE);
            if (share != null) {
                MixinDefinition.ShareSugar sugar = new MixinDefinition.ShareSugar();
                sugar.value = stringValue(share, "value", "");
                sugar.namespace = stringValue(share, "namespace", "");
                info.shareSugars.put(i, sugar);
                continue;
            }
            if (paramAnnotation(method, i, SUGAR_CANCELLABLE) != null) {
                info.cancellableParams.put(i, true);
            }
        }
        return info;
    }

    private static final class SigType {
        String raw;
        String desc;
        final List<String> args = new ArrayList<>();
    }

    private static void parseGenericParameterTypes(MethodNode method, java.util.Map<Integer, Type> out) {
        String sig = method.signature;
        if (sig == null || sig.isEmpty()) return;
        try {
            int i = 0;
            int len = sig.length();
            if (sig.charAt(i) == '<') {
                int depth = 0;
                for (; i < len; i++) {
                    char c = sig.charAt(i);
                    if (c == '<') depth++;
                    else if (c == '>') {
                        depth--;
                        if (depth == 0) { i++; break; }
                    }
                }
            }
            if (i >= len || sig.charAt(i) != '(') return;
            i++;
            int param = 0;
            while (i < len && sig.charAt(i) != ')') {
                int[] idx = {i};
                SigType t = parseSigType(sig, idx);
                i = idx[0];
                if ("com/llamalad7/mixinextras/sugar/ref/LocalRef".equals(t.raw) && !t.args.isEmpty()) {
                    Type inner = descriptorType(t.args.get(0));
                    if (inner != null) out.put(param, inner);
                }
                param++;
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static Type descriptorType(String desc) {
        if (desc == null || desc.isEmpty()) return null;
        if (desc.startsWith("L") && desc.endsWith(";")) {
            return Type.getObjectType(desc.substring(1, desc.length() - 1));
        }
        try {
            return Type.getType(desc);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static SigType parseSigType(String sig, int[] idxRef) {
        int i = idxRef[0];
        char c = sig.charAt(i);
        SigType result = new SigType();
        if ("BCDFIJSZ".indexOf(c) >= 0) {
            result.desc = String.valueOf(c);
            idxRef[0] = i + 1;
            return result;
        }
        if (c == '[') {
            idxRef[0] = i + 1;
            SigType inner = parseSigType(sig, idxRef);
            result.desc = "[" + inner.desc;
            return result;
        }
        if (c == 'T') {
            int end = sig.indexOf(';', i);
            result.desc = "Ljava/lang/Object;";
            idxRef[0] = end < 0 ? sig.length() : end + 1;
            return result;
        }
        if (c == 'L') {
            int j = i + 1;
            StringBuilder raw = new StringBuilder();
            while (j < sig.length()) {
                char ch = sig.charAt(j);
                if (ch == ';' || ch == '<') break;
                raw.append(ch);
                j++;
            }
            result.raw = raw.toString();
            result.desc = "L" + result.raw + ";";
            if (j < sig.length() && sig.charAt(j) == '<') {
                j++;
                while (j < sig.length() && sig.charAt(j) != '>') {
                    char ch = sig.charAt(j);
                    if (ch == '*') {
                        result.args.add("Ljava/lang/Object;");
                        j++;
                    } else if (ch == '+' || ch == '-') {
                        j++;
                        int[] sub = {j};
                        SigType arg = parseSigType(sig, sub);
                        result.args.add(arg.desc);
                        j = sub[0];
                    } else {
                        int[] sub = {j};
                        SigType arg = parseSigType(sig, sub);
                        result.args.add(arg.desc);
                        j = sub[0];
                    }
                }
                if (j < sig.length() && sig.charAt(j) == '>') j++;
            }
            if (j < sig.length() && sig.charAt(j) == ';') j++;
            idxRef[0] = j;
            return result;
        }
        throw new IllegalArgumentException("bad signature type " + c);
    }

    private static MixinDefinition.LocalSugar parseLocalSugar(AnnotationNode local) {
        MixinDefinition.LocalSugar sugar = new MixinDefinition.LocalSugar();
        sugar.argsOnly = booleanValue(local, "argsOnly", false);
        sugar.ordinal = intValue(local, "ordinal", -1);
        sugar.index = intValue(local, "index", -1);
        sugar.names = stringValues(local, "name");
        Object tv = value(local, "type");
        if (tv instanceof Type t && t.getSort() != Type.VOID) {
            sugar.explicitType = t;
        } else if (tv instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Type t && t.getSort() != Type.VOID) {
                    sugar.explicitType = t;
                    break;
                }
            }
        }
        return sugar;
    }

    private static void parseExpressionDefinitions(MixinDefinition def, java.util.List<AnnotationNode> annotations) {
        if (annotations == null) {
            return;
        }
        for (AnnotationNode ann : annotations) {
            if (MIXIN_EXTRAS_DEFINITIONS.equals(ann.desc)) {
                Object v = value(ann, "value");
                if (v instanceof AnnotationNode n) {
                    parseExpressionDefinition(def, n);
                } else if (v instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof AnnotationNode n) parseExpressionDefinition(def, n);
                    }
                }
            } else if (MIXIN_EXTRAS_DEFINITION.equals(ann.desc)) {
                parseExpressionDefinition(def, ann);
            }
        }
    }

    private static void parseExpressionDefinition(MixinDefinition def, AnnotationNode ann) {
        MixinDefinition.ExpressionDefinition d = new MixinDefinition.ExpressionDefinition();
        d.id = stringValue(ann, "id", "");
        if (d.id.isEmpty()) {
            return;
        }
        d.types.addAll(classValues(ann, "type"));
        d.fields.addAll(stringValues(ann, "field"));
        d.methods.addAll(stringValues(ann, "method"));
        Object locals = value(ann, "local");
        if (locals instanceof AnnotationNode n) {
            d.locals.add(parseLocalSugar(n));
        } else if (locals instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof AnnotationNode n) d.locals.add(parseLocalSugar(n));
            }
        }
        def.expressionDefinitions.put(d.id, d);
    }

    private static boolean containsCapture(Object value) {
        if (value == null) return false;
        if (value instanceof String s) return s.contains("CAPTURE_");
        if (value instanceof Object[] arr) {
            for (Object o : arr) if (containsCapture(o)) return true;
            return false;
        }
        if (value instanceof List<?> list) {
            for (Object o : list) if (containsCapture(o)) return true;
            return false;
        }
        return String.valueOf(value).contains("CAPTURE_");
    }

    private static MixinDefinition.AtSpec parseAt(AnnotationNode at, String expectedDesc) {
        if (at == null) {
            throw new MixtiException("Missing @At annotation");
        }
        MixinDefinition.AtSpec spec = new MixinDefinition.AtSpec();
        if (AT_OURS.equals(at.desc)) {
            spec.value = stringValue(at, "value", "").toUpperCase(java.util.Locale.ROOT);
            spec.target = stringValue(at, "target", "");
            spec.shift = stringValue(at, "shift", "BEFORE").toUpperCase(java.util.Locale.ROOT);
            spec.ordinal = intValue(at, "ordinal", -1);
        } else {
            spec.value = stringValue(at, "value", "").toUpperCase(java.util.Locale.ROOT);
            spec.target = stringValue(at, "target", "");
            Object shiftVal = value(at, "shift");
            if (shiftVal instanceof String[] e && e.length > 1) {
                spec.shift = e[1].toUpperCase(java.util.Locale.ROOT);
                if (spec.shift.equals("NONE")) {
                    spec.shift = "BEFORE";
                }
            } else if (shiftVal instanceof String s) {
                spec.shift = s.toUpperCase(java.util.Locale.ROOT);
            } else {
                spec.shift = "BEFORE";
            }
            spec.ordinal = intValue(at, "ordinal", -1);
            spec.by = intValue(at, "by", 0);
            spec.id = stringValue(at, "id", "");
            spec.slice = stringValue(at, "slice", "");
            spec.args = stringValues(at, "args").toArray(new String[0]);
            spec.opcode = intValue(at, "opcode", -1);
            if ("CONSTANT".equals(spec.value) && spec.args.length > 0) {
                spec.constant = parseArgumentConstant(spec.args);
            }
        }
        if (spec.value.isEmpty()) {
            throw new MixtiException("@At is missing its value (HEAD, RETURN, TAIL or INVOKE)");
        }
        if (!List.of("HEAD", "RETURN", "TAIL", "INVOKE", "INVOKE_ASSIGN", "NEW", "FIELD", "CONSTANT",
                "LOAD", "STORE", "MIXINEXTRAS:EXPRESSION", "MIXINEXTRAS:EXPRESSION:LAST").contains(spec.value)) {
            throw new MixtiException("Unsupported @At value: " + spec.value);
        }
        return spec;
    }

    private static void attachSlices(AnnotationNode ann, MixinDefinition.InjectionSpec spec) {
        List<AnnotationNode> sliceAnns = annotationValues(ann, "slice");
        if (sliceAnns.isEmpty()) return;
        List<MixinDefinition.AtSpec.SliceSpec> slices = new ArrayList<>();
        for (AnnotationNode sliceAnn : sliceAnns) {
            MixinDefinition.AtSpec.SliceSpec slice = new MixinDefinition.AtSpec.SliceSpec();
            AnnotationNode from = annotationValue(sliceAnn, "from");
            AnnotationNode to = annotationValue(sliceAnn, "to");
            slice.from = from != null ? parseAt(from, SPONGE_AT) : headAt();
            slice.to = to != null ? parseAt(to, SPONGE_AT) : tailAt();
            slices.add(slice);
        }
        if (spec.ats.isEmpty()) {
            MixinDefinition.AtSpec at = new MixinDefinition.AtSpec();
            at.value = "CONSTANT";
            spec.ats.add(at);
        }
        for (MixinDefinition.AtSpec at : spec.ats) {
            if (at.sliceSpec == null) {
                // Named slices via @At(slice=...) are rare; single-slice annotations
                // are by far the common case and apply directly.
                at.sliceSpec = slices.get(0);
            }
        }
    }

    private static MixinDefinition.AtSpec headAt() {
        MixinDefinition.AtSpec at = new MixinDefinition.AtSpec();
        at.value = "HEAD";
        return at;
    }

    private static MixinDefinition.AtSpec tailAt() {
        MixinDefinition.AtSpec at = new MixinDefinition.AtSpec();
        at.value = "TAIL";
        return at;
    }

    private static MixinDefinition.ConstantSpec parseArgumentConstant(String[] args) {
        MixinDefinition.ConstantSpec spec = new MixinDefinition.ConstantSpec();
        boolean any = false;
        for (String raw : args) {
            String arg = raw.trim();
            if (arg.isEmpty()) continue;
            int eq = arg.indexOf('=');
            String key = eq < 0 ? arg : arg.substring(0, eq).trim();
            String val = eq < 0 ? "" : arg.substring(eq + 1).trim();
            switch (key) {
                case "intValue" -> { spec.hasInt = true; spec.intValue = Integer.parseInt(val); any = true; }
                case "longValue" -> { spec.hasLong = true; spec.longValue = Long.parseLong(val); any = true; }
                case "floatValue" -> { spec.hasFloat = true; spec.floatValue = Float.parseFloat(val); any = true; }
                case "doubleValue" -> { spec.hasDouble = true; spec.doubleValue = Double.parseDouble(val); any = true; }
                case "stringValue" -> { spec.hasString = true; spec.stringValue = val; any = true; }
                case "classValue" -> {
                    String c = val;
                    if (c.startsWith("L") && c.endsWith(";")) {
                        spec.classValue = Type.getObjectType(c.substring(1, c.length() - 1));
                    } else {
                        spec.classValue = Type.getObjectType(c.replace('.', '/'));
                    }
                    spec.hasClass = true;
                    any = true;
                }
                case "nullValue" -> { spec.nullValue = true; any = true; }
                case "ordinal" -> spec.ordinal = Integer.parseInt(val);
                default -> {
                }
            }
        }
        return any ? spec : null;
    }

    private static MixinDefinition.ConstantSpec parseConstant(AnnotationNode c) {
        MixinDefinition.ConstantSpec spec = new MixinDefinition.ConstantSpec();
        spec.nullValue = booleanValue(c, "nullValue", false);
        spec.ordinal = intValue(c, "ordinal", -1);
        if (hasElement(c, "intValue")) {
            spec.hasInt = true;
            spec.intValue = intValue(c, "intValue", 0);
        }
        if (hasElement(c, "floatValue")) {
            spec.hasFloat = true;
            spec.floatValue = floatValue(c, "floatValue", 0f);
        }
        if (hasElement(c, "longValue")) {
            spec.hasLong = true;
            spec.longValue = longValue(c, "longValue", 0L);
        }
        if (hasElement(c, "doubleValue")) {
            spec.hasDouble = true;
            spec.doubleValue = doubleValue(c, "doubleValue", 0d);
        }
        if (hasElement(c, "stringValue")) {
            spec.hasString = true;
            spec.stringValue = stringValue(c, "stringValue", "");
        }
        if (hasElement(c, "classValue")) {
            Object cv = value(c, "classValue");
            if (cv instanceof Type t && t.getSort() != Type.VOID) {
                spec.hasClass = true;
                spec.classValue = t;
            }
        }
        return spec;
    }

    private static void addTarget(MixinDefinition def, String internal) {
        if (!def.targets.contains(internal)) {
            def.targets.add(internal);
        }
    }

    // ------------------------------------------------------------------
    // Annotation helpers
    // ------------------------------------------------------------------

    public static AnnotationNode findAnnotation(List<AnnotationNode> annotations, String desc) {
        if (annotations == null) {
            return null;
        }
        for (AnnotationNode a : annotations) {
            if (desc.equals(a.desc)) {
                return a;
            }
        }
        return null;
    }

    public static boolean hasAnnotation(List<AnnotationNode> annotations, String desc) {
        return findAnnotation(annotations, desc) != null;
    }

    public static AnnotationNode findAnnotationBoth(List<AnnotationNode> visible,
                                                   List<AnnotationNode> invisible, String desc) {
        AnnotationNode a = findAnnotation(visible, desc);
        return a != null ? a : findAnnotation(invisible, desc);
    }

    private static AnnotationNode paramAnnotation(MethodNode method, int param, String desc) {
        AnnotationNode a = findParamAnnotation(method.visibleParameterAnnotations, param, desc);
        if (a != null) return a;
        return findParamAnnotation(method.invisibleParameterAnnotations, param, desc);
    }

    private static AnnotationNode findParamAnnotation(List<AnnotationNode>[] arrays, int param, String desc) {
        if (arrays == null) {
            return null;
        }
        // javac puts synthetic leading parameters at the start; ASM exposes annotable count
        // but normal mixin handlers do not have synthetic leading params, so index directly.
        if (param < 0 || param >= arrays.length) {
            return null;
        }
        return findAnnotation(arrays[param], desc);
    }

    public static Object value(AnnotationNode annotation, String name) {
        if (annotation == null || annotation.values == null) {
            return null;
        }
        for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (name.equals(annotation.values.get(i))) {
                return annotation.values.get(i + 1);
            }
        }
        return null;
    }

    public static boolean hasElement(AnnotationNode annotation, String name) {
        if (annotation == null || annotation.values == null) {
            return false;
        }
        for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (name.equals(annotation.values.get(i))) {
                return true;
            }
        }
        return false;
    }

    public static String stringValue(AnnotationNode a, String name, String def) {
        Object v = value(a, name);
        return v instanceof String s ? s : def;
    }

    public static boolean booleanValue(AnnotationNode a, String name, boolean def) {
        Object v = value(a, name);
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return def;
    }

    public static int intValue(AnnotationNode a, String name, int def) {
        Object v = value(a, name);
        return v instanceof Number n ? n.intValue() : def;
    }

    public static float floatValue(AnnotationNode a, String name, float def) {
        Object v = value(a, name);
        return v instanceof Number n ? n.floatValue() : def;
    }

    public static long longValue(AnnotationNode a, String name, long def) {
        Object v = value(a, name);
        return v instanceof Number n ? n.longValue() : def;
    }

    public static double doubleValue(AnnotationNode a, String name, double def) {
        Object v = value(a, name);
        return v instanceof Number n ? n.doubleValue() : def;
    }

    public static List<String> stringValues(AnnotationNode a, String name) {
        Object v = value(a, name);
        List<String> out = new ArrayList<>();
        if (v instanceof String s) {
            out.add(s);
        } else if (v instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof String s) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    public static List<Type> classValues(AnnotationNode a, String name) {
        Object v = value(a, name);
        List<Type> out = new ArrayList<>();
        if (v instanceof Type t) {
            out.add(t);
        } else if (v instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Type t) {
                    out.add(t);
                }
            }
        }
        return out;
    }

    public static AnnotationNode annotationValue(AnnotationNode a, String name) {
        return firstAnnotationValue(a, name);
    }

    public static AnnotationNode firstAnnotationValue(AnnotationNode a, String name) {
        Object v = value(a, name);
        if (v instanceof AnnotationNode n) {
            return n;
        }
        if (v instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof AnnotationNode n) {
                    return n;
                }
            }
        }
        return null;
    }

    public static List<AnnotationNode> annotationValues(AnnotationNode a, String name) {
        Object v = value(a, name);
        List<AnnotationNode> out = new ArrayList<>();
        if (v instanceof AnnotationNode n) {
            out.add(n);
        } else if (v instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof AnnotationNode n) {
                    out.add(n);
                }
            }
        }
        return out;
    }
}
