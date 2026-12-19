package io.mikaple.mixti.internal;

import io.mikaple.mixti.MixtiException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Applies all registered mixin plans to one target class file using ASM. */
public final class TargetTransformer implements Opcodes {
    public record TransformResult(byte[] bytes, boolean schemaApplied) {
    }

    private static final Type VOID_TYPE = Type.VOID_TYPE;
    private static final Type BOOLEAN_TYPE = Type.BOOLEAN_TYPE;
    private static final Type OBJECT_TYPE = Type.getType(Object.class);
    private static final Type CLASS_TYPE = Type.getType(Class.class);
    private static final Type STRING_TYPE = Type.getType(String.class);
    private static final String SHADOW_SUPPORT = "io/mikaple/mixti/internal/ShadowSupport";
    private static final String WRAP_SUPPORT = "io/mikaple/mixti/internal/WrapOperationSupport";
    private static final String REFS = "io/mikaple/mixti/internal/Refs";
    private static final String ARGS_TYPE = "org/spongepowered/asm/mixin/injection/invoke/arg/Args";
    private static final String OUR_CI = "io/mikaple/mixti/callback/CallbackInfo";
    private static final String OUR_CIR = "io/mikaple/mixti/callback/CallbackInfoReturnable";
    private static final String SPONGE_CI = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
    private static final String SPONGE_CIR = "org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable";
    private static final String OPERATION = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";

    private TargetTransformer() {
    }

    public static TransformResult transform(String targetInternalName, byte[] classBytes,
                                            List<MixinPlan> plans, ClassLoader loader,
                                            boolean retransforming, boolean schemaAllowed) {
        ClassNode target = new ClassNode();
        new ClassReader(classBytes).accept(target, 0);
        if (plans == null || plans.isEmpty()) {
            return new TransformResult(classBytes, false);
        }
        List<MixinPlan> ordered = new ArrayList<>(plans);
        ordered.sort(Comparator.comparingInt(MixinPlan::priority).reversed()
                .thenComparingLong(MixinPlan::sequence));

        Type targetType = Type.getObjectType(targetInternalName);
        Map<MethodNode, List<ResolvedOp>> opsByMethod = new IdentityHashMap<>();
        List<MethodNode> orderedMethods = new ArrayList<>();
        SchemaOps schema = new SchemaOps();

        for (MixinPlan plan : ordered) {
            collectPlan(target, targetType, plan, opsByMethod, orderedMethods, schema);
        }

        boolean hasWrapMethod = false;
        for (List<ResolvedOp> ops : opsByMethod.values()) {
            for (ResolvedOp op : ops) {
                if (op.spec.kind == MixinDefinition.Kind.WRAP_METHOD) {
                    hasWrapMethod = true;
                }
            }
        }
        boolean schemaNeeded = schema.wouldChange(target) || hasWrapMethod;
        if (schemaNeeded && retransforming && !schemaAllowed) {
            throw new MixtiException("Target " + targetInternalName.replace('/', '.')
                    + " is already loaded and this mixin requires schema changes "
                    + "(@Accessor/@Invoker/interface/WrapMethod). Register schema-changing mixins "
                    + "before the target class is loaded.");
        }
        schema.apply(target, targetType);

        if (opsByMethod.isEmpty() && !schemaNeeded) {
            return new TransformResult(classBytes, false);
        }

        for (MethodNode method : orderedMethods) {
            List<ResolvedOp> ops = opsByMethod.get(method);
            if (ops == null || ops.isEmpty()) {
                continue;
            }
            new MethodPatcher(target, method, ops, targetType, loader).patch();
        }

        ClassWriter cw = new AsmUtil.SafeClassWriter(loader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        target.accept(cw);
        return new TransformResult(cw.toByteArray(), schemaNeeded);
    }

    /**
     * Patches only method bodies of an already-loaded target class; schema members
     * (interfaces/accessors/merged methods) are handled by the separate shadow class.
     * The load-time path above is untouched.
     */
    public static byte[] transformMethodsOnly(String targetInternalName, byte[] classBytes,
                                              List<MixinPlan> plans, ClassLoader loader) {
        if (plans == null || plans.isEmpty()) {
            return classBytes;
        }
        ClassNode target = new ClassNode();
        new ClassReader(classBytes).accept(target, 0);
        List<MixinPlan> ordered = new ArrayList<>(plans);
        ordered.sort(Comparator.comparingInt(MixinPlan::priority).reversed()
                .thenComparingLong(MixinPlan::sequence));
        Type targetType = Type.getObjectType(targetInternalName);
        Map<MethodNode, List<ResolvedOp>> opsByMethod = new IdentityHashMap<>();
        List<MethodNode> orderedMethods = new ArrayList<>();
        SchemaOps schema = new SchemaOps();
        for (MixinPlan plan : ordered) {
            collectPlan(target, targetType, plan, opsByMethod, orderedMethods, schema);
        }
        if (opsByMethod.isEmpty()) {
            return classBytes;
        }
        for (List<ResolvedOp> ops : opsByMethod.values()) {
            for (ResolvedOp op : ops) {
                if (op.spec.kind == MixinDefinition.Kind.WRAP_METHOD) {
                    throw new MixtiException("Target " + targetInternalName.replace('/', '.')
                            + " is already loaded: @WrapMethod is not supported by the klass-swap shadow path");
                }
            }
        }
        for (MethodNode method : orderedMethods) {
            List<ResolvedOp> ops = opsByMethod.get(method);
            if (ops == null || ops.isEmpty()) {
                continue;
            }
            new MethodPatcher(target, method, ops, targetType, loader).patch();
        }
        ClassWriter cw = new AsmUtil.SafeClassWriter(loader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        target.accept(cw);
        return cw.toByteArray();
    }

    // ------------------------------------------------------------------
    // Plan collection and validation
    // ------------------------------------------------------------------

    private static void collectPlan(ClassNode target, Type targetType, MixinPlan plan,
                                    Map<MethodNode, List<ResolvedOp>> opsByMethod,
                                    List<MethodNode> orderedMethods, SchemaOps schema) {
        MixinDefinition def = plan.definition();
        String context = "mixin " + def.mixinInternalName.replace('/', '.') + " -> target "
                + targetType.getClassName();
        schema.addFromMixin(def, plan);

        for (MixinDefinition.InjectionSpec spec : def.injections) {
            List<MethodNode> targetMethods = resolveTargets(target, spec, context);
            for (MethodNode targetMethod : targetMethods) {
                ResolvedHandler handler = resolveHandler(def, plan, spec, targetType, context);
                validateOp(handler, spec, targetMethod, targetType, context);
                ResolvedOp op = new ResolvedOp(plan, spec, handler, context);
                List<ResolvedOp> ops = opsByMethod.get(targetMethod);
                if (ops == null) {
                    ops = new ArrayList<>();
                    opsByMethod.put(targetMethod, ops);
                    orderedMethods.add(targetMethod);
                }
                ops.add(op);
            }
        }
    }

    private static List<MethodNode> resolveTargets(ClassNode target, MixinDefinition.InjectionSpec spec,
                                                   String context) {
        List<MethodNode> result = new ArrayList<>();
        List<String> selectors = spec.methods;
        if ((selectors == null || selectors.isEmpty())
                && (spec.kind == MixinDefinition.Kind.OVERWRITE)) {
            String name = spec.handler.name;
            String desc = spec.handler.desc;
            for (MethodNode m : target.methods) {
                if (m.name.equals(name) && m.desc.equals(desc)) {
                    result.add(m);
                }
            }
            if (result.isEmpty()) {
                throw new MixtiException(context + ": @Overwrite handler " + name + desc
                        + " has no matching target method");
            }
            return result;
        }
        if (selectors == null || selectors.isEmpty()) {
            if (spec.kind == MixinDefinition.Kind.WRAP_METHOD) {
                String name = spec.handler.name;
                for (MethodNode m : target.methods) {
                    if (m.name.equals(name)) {
                        result.add(m);
                    }
                }
                if (!result.isEmpty()) {
                    return result;
                }
            }
            throw new MixtiException(context + ": empty method selector list for " + spec.kind);
        }
        for (String selector : selectors) {
            int open = selector.indexOf('(');
            String name = open < 0 ? selector.trim() : selector.substring(0, open).trim();
            String desc = open < 0 ? null : selector.substring(open).trim();
            List<MethodNode> matches = new ArrayList<>();
            for (MethodNode m : target.methods) {
                if (!m.name.equals(name)) continue;
                if (desc != null && !m.desc.equals(desc)) continue;
                matches.add(m);
            }
            if (matches.isEmpty()) {
                throw new MixtiException(context + ": target method not found: " + selector);
            }
            if (desc == null && matches.size() > 1) {
                List<MethodNode> filtered = new ArrayList<>();
                List<Type> normals = handlerNormalTypes(spec.handler);
                for (MethodNode m : matches) {
                    Type[] args = Type.getArgumentTypes(m.desc);
                    if (normals.size() > args.length) {
                        continue;
                    }
                    boolean ok = true;
                    for (int i = 0; i < normals.size(); i++) {
                        if (!normals.get(i).equals(args[i])) {
                            ok = false;
                            break;
                        }
                    }
                    if (ok) {
                        filtered.add(m);
                    }
                }
                if (filtered.size() == 1) {
                    matches = filtered;
                } else {
                    throw new MixtiException(context + ": selector '" + selector
                            + "' is ambiguous; specify a full method descriptor");
                }
            }
            for (MethodNode m : matches) {
                if (!result.contains(m)) {
                    result.add(m);
                }
            }
        }
        return result;
    }

    private static ResolvedHandler resolveHandler(MixinDefinition def, MixinPlan plan,
                                                  MixinDefinition.InjectionSpec spec, Type targetType,
                                                  String context) {
        if (spec.handler == null) {
            throw new MixtiException(context + ": injection has no handler method");
        }
        MixinDefinition.HandlerInfo info = spec.handler;
        Type[] argTypes = Type.getArgumentTypes(info.desc);
        List<ParamSpec> params = new ArrayList<>();
        int normal = 0;
        int callbacks = 0;
        int operations = 0;
        for (int i = 0; i < argTypes.length; i++) {
            Type type = argTypes[i];
            ParamSpec p = new ParamSpec();
            p.type = type;
            MixinDefinition.LocalSugar local = info.localSugars.get(i);
            MixinDefinition.ShareSugar share = info.shareSugars.get(i);
            if (local != null) {
                p.kind = ParamKind.LOCAL;
                p.local = local;
            } else if (share != null) {
                p.kind = ParamKind.SHARE;
                p.share = share;
            } else if (callbackKind(type) != null) {
                p.kind = ParamKind.CALLBACK;
                p.callbackKind = callbackKind(type);
                callbacks++;
            } else if (type.getDescriptor().equals("L" + OPERATION + ";")) {
                p.kind = ParamKind.OPERATION;
                operations++;
            } else {
                p.kind = ParamKind.NORMAL;
                p.normalIndex = normal++;
            }
            params.add(p);
        }
        boolean handlerInstance = !info.isStatic;
        String helperDesc = handlerInstance ? AsmUtil.prependArgument(info.desc, targetType) : info.desc;
        return new ResolvedHandler(plan.helperInternalName(), info.name, helperDesc,
                handlerInstance, info.returnType(), info, params, normal, callbacks, operations);
    }

    private static void validateOp(ResolvedHandler handler, MixinDefinition.InjectionSpec spec,
                                   MethodNode target, Type targetType, String context) {
        Type targetReturn = Type.getReturnType(target.desc);
        Type[] targetArgs = Type.getArgumentTypes(target.desc);
        boolean targetStatic = (target.access & ACC_STATIC) != 0;
        boolean instanceNeedsTarget = handler.handlerInstance && targetStatic;

        for (MixinDefinition.AtSpec at : spec.ats) {
            if (at.value == null || at.value.isEmpty()) {
                throw new MixtiException(context + ": injection is missing @At");
            }
        }

        switch (spec.kind) {
            case INJECT -> {
                if (handler.returnType.getSort() != Type.VOID) {
                    throw new MixtiException(context + ": @Inject handler " + handler.info.name + " must return void");
                }
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @Inject handler cannot target a static method");
                }
                validatePrefix(handler, targetArgs, "@Inject", context);
                if (handler.callbackCount > 1 || handler.operationCount > 0) {
                    throw new MixtiException(context + ": invalid @Inject handler parameters");
                }
                if (handler.callbackCount == 1) {
                    CallbackKind kind = handler.callbackKind();
                    if (targetReturn.getSort() == Type.VOID && (kind == CallbackKind.OUR_RET || kind == CallbackKind.SPONGE_RET)) {
                        throw new MixtiException(context + ": void target method requires CallbackInfo");
                    }
                    if (targetReturn.getSort() != Type.VOID && (kind == CallbackKind.OUR_VOID || kind == CallbackKind.SPONGE_VOID)) {
                        throw new MixtiException(context + ": non-void target method requires CallbackInfoReturnable");
                    }
                }
                if (spec.cancellable && handler.callbackCount == 0) {
                    throw new MixtiException(context + ": cancellable @Inject requires a CallbackInfo parameter");
                }
                if (spec.ats.isEmpty()) {
                    MixinDefinition.AtSpec at = new MixinDefinition.AtSpec();
                    at.value = "HEAD";
                    spec.ats.add(at);
                }
                for (MixinDefinition.AtSpec at : spec.ats) {
                    switch (at.value) {
                        case "HEAD", "RETURN", "TAIL" -> {
                        }
                        case "INVOKE" -> parseInvokePattern(at, context);
                        default -> throw new MixtiException(context + ": unsupported @At " + at.value);
                    }
                }
            }
            case REDIRECT -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @Redirect handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0) {
                    throw new MixtiException(context + ": invalid @Redirect handler parameters");
                }
                requireInvokeAt(spec, "@Redirect", context);
            }
            case OVERWRITE -> {
                if (target.name.equals("<init>")) {
                    throw new MixtiException(context + ": @Overwrite cannot target constructors");
                }
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @Overwrite handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0) {
                    throw new MixtiException(context + ": @Overwrite handler cannot take CallbackInfo/Operation");
                }
                validateExactParams(handler, targetArgs, "@Overwrite", context);
                if (!handler.returnType.equals(targetReturn)) {
                    throw new MixtiException(context + ": @Overwrite return type mismatch");
                }
            }
            case WRAP_OPERATION -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @WrapOperation handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount != 1) {
                    throw new MixtiException(context + ": @WrapOperation handler needs exactly one Operation parameter");
                }
                requireInvokeAt(spec, "@WrapOperation", context);
            }
            case WRAP_WITH_CONDITION -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @WrapWithCondition handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0) {
                    throw new MixtiException(context + ": invalid @WrapWithCondition handler parameters");
                }
                if (!handler.returnType.equals(BOOLEAN_TYPE)) {
                    throw new MixtiException(context + ": @WrapWithCondition handler must return boolean");
                }
                requireInvokeAt(spec, "@WrapWithCondition", context);
            }
            case MODIFY_EXPRESSION_VALUE -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @ModifyExpressionValue handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount != 1) {
                    throw new MixtiException(context + ": @ModifyExpressionValue handler needs one value parameter");
                }
                requireInvokeAt(spec, "@ModifyExpressionValue", context);
            }
            case MODIFY_RETURN_VALUE -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @ModifyReturnValue handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount != 1) {
                    throw new MixtiException(context + ": @ModifyReturnValue handler needs one value parameter");
                }
                if (targetReturn.getSort() == Type.VOID) {
                    throw new MixtiException(context + ": @ModifyReturnValue cannot target a void method");
                }
                Type p0 = firstNormalType(handler);
                if (!p0.equals(targetReturn) || !handler.returnType.equals(targetReturn)) {
                    throw new MixtiException(context + ": @ModifyReturnValue type mismatch");
                }
                if (spec.ats.isEmpty()) {
                    MixinDefinition.AtSpec at = new MixinDefinition.AtSpec();
                    at.value = "RETURN";
                    spec.ats.add(at);
                }
                for (MixinDefinition.AtSpec at : spec.ats) {
                    if (!at.value.equals("RETURN") && !at.value.equals("TAIL")) {
                        throw new MixtiException(context + ": @ModifyReturnValue only supports RETURN/TAIL");
                    }
                }
            }
            case MODIFY_RECEIVER -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @ModifyReceiver handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount != 1) {
                    throw new MixtiException(context + ": @ModifyReceiver handler needs one receiver parameter");
                }
                Type p0 = firstNormalType(handler);
                if (p0.getSort() != Type.OBJECT && p0.getSort() != Type.ARRAY) {
                    throw new MixtiException(context + ": @ModifyReceiver parameter must be a reference type");
                }
                if (handler.returnType.getSort() != Type.OBJECT && handler.returnType.getSort() != Type.ARRAY) {
                    throw new MixtiException(context + ": @ModifyReceiver must return a reference type");
                }
                requireInvokeAt(spec, "@ModifyReceiver", context);
            }
            case MODIFY_VARIABLE -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @ModifyVariable handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount != 1) {
                    throw new MixtiException(context + ": @ModifyVariable handler needs one value parameter");
                }
                if (!handler.returnType.equals(firstNormalType(handler))) {
                    throw new MixtiException(context + ": @ModifyVariable return type must match its parameter");
                }
                if (spec.ats.isEmpty()) {
                    MixinDefinition.AtSpec at = new MixinDefinition.AtSpec();
                    at.value = "HEAD";
                    spec.ats.add(at);
                }
                for (MixinDefinition.AtSpec at : spec.ats) {
                    if (!at.value.equals("HEAD")) {
                        throw new MixtiException(context + ": @ModifyVariable currently supports @At(\"HEAD\") only");
                    }
                }
            }
            case MODIFY_ARG -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @ModifyArg handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount != 1) {
                    throw new MixtiException(context + ": @ModifyArg handler needs one argument parameter");
                }
                if (!handler.returnType.equals(firstNormalType(handler))) {
                    throw new MixtiException(context + ": @ModifyArg return type must match its parameter");
                }
                requireInvokeAt(spec, "@ModifyArg", context);
            }
            case MODIFY_ARGS -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @ModifyArgs handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount != 1
                        || !firstNormalType(handler).getDescriptor().equals("L" + ARGS_TYPE + ";")
                        || handler.returnType.getSort() != Type.VOID) {
                    throw new MixtiException(context + ": @ModifyArgs handler must take one Args parameter and return void");
                }
                requireInvokeAt(spec, "@ModifyArgs", context);
            }
            case MODIFY_CONSTANT -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @ModifyConstant handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount != 1) {
                    throw new MixtiException(context + ": @ModifyConstant handler needs one constant parameter");
                }
                if (!handler.returnType.equals(firstNormalType(handler))) {
                    throw new MixtiException(context + ": @ModifyConstant return type must match its parameter");
                }
                if (spec.constants.isEmpty()) {
                    throw new MixtiException(context + ": @ModifyConstant needs at least one @Constant");
                }
            }
            case WRAP_METHOD -> {
                if (target.name.equals("<init>")) {
                    throw new MixtiException(context + ": @WrapMethod cannot target constructors");
                }
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @WrapMethod handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount != 1) {
                    throw new MixtiException(context + ": @WrapMethod handler needs exactly one Operation parameter");
                }
                validateExactParams(handler, targetArgs, "@WrapMethod", context);
                if (!handler.returnType.equals(targetReturn)) {
                    throw new MixtiException(context + ": @WrapMethod return type mismatch");
                }
            }
        }
    }

    private static void requireInvokeAt(MixinDefinition.InjectionSpec spec, String name, String context) {
        if (spec.ats.isEmpty()) {
            throw new MixtiException(context + ": " + name + " requires @At(\"INVOKE\")");
        }
        for (MixinDefinition.AtSpec at : spec.ats) {
            if (!at.value.equals("INVOKE")) {
                throw new MixtiException(context + ": " + name + " only supports @At(\"INVOKE\")");
            }
            parseInvokePattern(at, context);
        }
    }

    private static Type firstNormalType(ResolvedHandler handler) {
        for (ParamSpec p : handler.params) {
            if (p.kind == ParamKind.NORMAL) {
                return p.type;
            }
        }
        throw new MixtiException("Missing normal handler parameter");
    }

    private static List<Type> handlerNormalTypes(MixinDefinition.HandlerInfo info) {
        List<Type> out = new ArrayList<>();
        if (info == null) {
            return out;
        }
        Type[] args = Type.getArgumentTypes(info.desc);
        for (int i = 0; i < args.length; i++) {
            Type t = args[i];
            if (info.localSugars.containsKey(i) || info.shareSugars.containsKey(i)) {
                continue;
            }
            if (callbackKind(t) != null) {
                continue;
            }
            if (t.getDescriptor().equals("L" + OPERATION + ";")) {
                continue;
            }
            out.add(t);
        }
        return out;
    }

    private static void validatePrefix(ResolvedHandler handler, Type[] targetArgs, String name, String context) {
        int i = 0;
        for (ParamSpec p : handler.params) {
            if (p.kind != ParamKind.NORMAL) continue;
            if (i >= targetArgs.length) {
                throw new MixtiException(context + ": " + name + " handler takes too many parameters");
            }
            if (!p.type.equals(targetArgs[i])) {
                throw new MixtiException(context + ": " + name + " handler parameter " + i + " type mismatch: "
                        + p.type.getDescriptor() + " vs " + targetArgs[i].getDescriptor());
            }
            i++;
        }
    }

    private static void validateExactParams(ResolvedHandler handler, Type[] targetArgs, String name, String context) {
        if (handler.normalCount != targetArgs.length) {
            throw new MixtiException(context + ": " + name + " handler parameter count mismatch: "
                    + handler.normalCount + " vs " + targetArgs.length);
        }
        int i = 0;
        for (ParamSpec p : handler.params) {
            if (p.kind != ParamKind.NORMAL) continue;
            if (!p.type.equals(targetArgs[i])) {
                throw new MixtiException(context + ": " + name + " handler parameter " + i + " type mismatch");
            }
            i++;
        }
    }

    private static CallbackKind callbackKind(Type type) {
        return switch (type.getInternalName()) {
            case OUR_CI -> CallbackKind.OUR_VOID;
            case OUR_CIR -> CallbackKind.OUR_RET;
            case SPONGE_CI -> CallbackKind.SPONGE_VOID;
            case SPONGE_CIR -> CallbackKind.SPONGE_RET;
            default -> null;
        };
    }

    private static InvokePattern parseInvokePattern(MixinDefinition.AtSpec at, String context) {
        String target = at.target;
        if (target == null || target.isEmpty()) {
            throw new MixtiException(context + ": @At(\"INVOKE\") requires a target");
        }
        if (!target.startsWith("L")) {
            throw new MixtiException(context + ": invalid INVOKE target (expected Lowner;name(desc)ret): " + target);
        }
        int semi = target.indexOf(';');
        if (semi < 0) {
            throw new MixtiException(context + ": invalid INVOKE target: " + target);
        }
        int open = target.indexOf('(', semi);
        if (open < 0) {
            throw new MixtiException(context + ": invalid INVOKE target: " + target);
        }
        String owner = target.substring(1, semi);
        String name = target.substring(semi + 1, open);
        String desc = target.substring(open);
        return new InvokePattern(owner, name, desc);
    }

    // ------------------------------------------------------------------
    // Model
    // ------------------------------------------------------------------

    private enum ParamKind {
        NORMAL, CALLBACK, OPERATION, LOCAL, SHARE
    }

    private enum CallbackKind {
        OUR_VOID, OUR_RET, SPONGE_VOID, SPONGE_RET
    }

    private static final class ParamSpec {
        ParamKind kind;
        Type type;
        int normalIndex;
        MixinDefinition.LocalSugar local;
        MixinDefinition.ShareSugar share;
        CallbackKind callbackKind;
    }

    private static final class ResolvedHandler {
        final String helperInternal;
        final String helperMethodName;
        final String helperMethodDesc;
        final boolean handlerInstance;
        final Type returnType;
        final MixinDefinition.HandlerInfo info;
        final List<ParamSpec> params;
        final int normalCount;
        final int callbackCount;
        final int operationCount;

        ResolvedHandler(String helperInternal, String helperMethodName, String helperMethodDesc,
                        boolean handlerInstance, Type returnType, MixinDefinition.HandlerInfo info,
                        List<ParamSpec> params, int normalCount, int callbackCount, int operationCount) {
            this.helperInternal = helperInternal;
            this.helperMethodName = helperMethodName;
            this.helperMethodDesc = helperMethodDesc;
            this.handlerInstance = handlerInstance;
            this.returnType = returnType;
            this.info = info;
            this.params = params;
            this.normalCount = normalCount;
            this.callbackCount = callbackCount;
            this.operationCount = operationCount;
        }

        CallbackKind callbackKind() {
            for (ParamSpec p : params) {
                if (p.kind == ParamKind.CALLBACK) {
                    return p.callbackKind;
                }
            }
            return null;
        }
    }

    private static final class ResolvedOp {
        final MixinPlan plan;
        final MixinDefinition.InjectionSpec spec;
        final ResolvedHandler handler;
        final String context;

        ResolvedOp(MixinPlan plan, MixinDefinition.InjectionSpec spec, ResolvedHandler handler, String context) {
            this.plan = plan;
            this.spec = spec;
            this.handler = handler;
            this.context = context;
        }
    }

    private record InvokePattern(String owner, String name, String desc) {
        boolean matches(MethodInsnNode insn) {
            return insn.owner.equals(owner) && insn.name.equals(name) && insn.desc.equals(desc);
        }
    }

    private record ValueSlot(Type type, int slot) {
    }

    private record ShareSlot(String key, Type type, int slot, int[] allocated) {
    }

    public static final class SchemaOps {
        final Set<String> interfaces = new LinkedHashSet<>();
        final List<AccessorContribution> accessors = new ArrayList<>();
        final List<MethodContribution> mergedMethods = new ArrayList<>();

        public void addFromMixin(MixinDefinition def, MixinPlan plan) {
            if (def.isInterface) {
                interfaces.add(def.mixinInternalName);
            } else {
                interfaces.addAll(def.classNode.interfaces);
            }
            for (MixinDefinition.AccessorSpec spec : def.accessors) {
                accessors.add(new AccessorContribution(def, plan, spec));
            }
            Set<String> handlerKeys = new LinkedHashSet<>();
            for (MixinDefinition.InjectionSpec spec : def.injections) {
                if (spec.handler != null) {
                    handlerKeys.add(spec.handler.key);
                }
            }
            Set<String> accessorKeys = new LinkedHashSet<>();
            for (MixinDefinition.AccessorSpec spec : def.accessors) {
                accessorKeys.add(MixinDefinition.methodKey(spec.methodName, spec.methodDesc));
            }
            for (MethodNode m : def.classNode.methods) {
                if (m.name.equals("<init>") || m.name.equals("<clinit>")) continue;
                if ((m.access & ACC_PRIVATE) != 0) continue;
                if ((m.access & (ACC_ABSTRACT | ACC_NATIVE)) != 0) continue;
                if (m.instructions == null || m.instructions.size() == 0) continue;
                String key = MixinDefinition.methodKey(m);
                if (def.shadowMethods.containsKey(key)) continue;
                if (handlerKeys.contains(key)) continue;
                if (accessorKeys.contains(key)) continue;
                mergedMethods.add(new MethodContribution(def, plan, m));
            }
        }

        public boolean wouldChange(ClassNode target) {
            for (String iface : interfaces) {
                if (!target.interfaces.contains(iface)) {
                    return true;
                }
            }
            for (AccessorContribution a : accessors) {
                if (findMethod(target, a.spec.methodName, a.spec.methodDesc) == null) {
                    return true;
                }
            }
            for (MethodContribution m : mergedMethods) {
                if (findMethod(target, m.method.name, m.method.desc) == null) {
                    return true;
                }
            }
            return false;
        }

        public void apply(ClassNode target, Type targetType) {
            applyInternal(target, targetType, target);
        }

        /** Applies only the merged interfaces/methods to a standalone shadow subclass. */
        public void applyToShadow(ClassNode shadow, Type targetType, ClassNode baseTarget) {
            applyInternal(shadow, targetType, baseTarget);
        }

        private void applyInternal(ClassNode target, Type targetType, ClassNode baseTarget) {
            for (String iface : interfaces) {
                if (!target.interfaces.contains(iface)) {
                    target.interfaces.add(iface);
                }
            }
            for (AccessorContribution a : accessors) {
                if (findMethod(baseTarget, a.spec.methodName, a.spec.methodDesc) != null
                        || findMethod(target, a.spec.methodName, a.spec.methodDesc) != null) {
                    continue;
                }
                MethodNode m = new MethodNode(ACC_PUBLIC | (a.spec.methodStatic ? ACC_STATIC : 0),
                        a.spec.methodName, a.spec.methodDesc, null, null);
                InsnList insns = m.instructions;
                Type[] originalArgs = Type.getArgumentTypes(a.spec.methodDesc);
                Type returnType = Type.getReturnType(a.spec.methodDesc);
                if (!a.spec.methodStatic) {
                    insns.add(new VarInsnNode(ALOAD, 0));
                }
                int[] slots = paramSlots(originalArgs, a.spec.methodStatic);
                for (int i = 0; i < originalArgs.length; i++) {
                    AsmUtil.load(insns, originalArgs[i], slots[i]);
                }
                String helperDesc = a.spec.methodStatic ? a.spec.methodDesc
                        : AsmUtil.prependArgument(a.spec.methodDesc, targetType);
                AsmUtil.invokeStatic(insns, a.plan.helperInternalName(), a.spec.methodName, helperDesc);
                insns.add(new InsnNode(AsmUtil.returnOpcode(returnType)));
                target.methods.add(m);
            }
            for (MethodContribution contribution : mergedMethods) {
                MethodNode src = contribution.method;
                if (findMethod(baseTarget, src.name, src.desc) != null
                        || findMethod(target, src.name, src.desc) != null) {
                    continue;
                }
                boolean isStatic = (src.access & ACC_STATIC) != 0;
                int visibility = src.access & (ACC_PUBLIC | ACC_PROTECTED | ACC_PRIVATE);
                int access = visibility | (isStatic ? ACC_STATIC : 0);
                String[] exceptions = src.exceptions == null ? null
                        : src.exceptions.toArray(new String[0]);
                MethodNode m = new MethodNode(access, src.name, src.desc, null, exceptions);
                InsnList insns = m.instructions;
                Type[] args = Type.getArgumentTypes(src.desc);
                Type returnType = Type.getReturnType(src.desc);
                if (!isStatic) {
                    insns.add(new VarInsnNode(ALOAD, 0));
                }
                int[] slots = paramSlots(args, isStatic);
                for (int i = 0; i < args.length; i++) {
                    AsmUtil.load(insns, args[i], slots[i]);
                }
                String helperDesc = isStatic ? src.desc
                        : AsmUtil.prependArgument(src.desc, targetType);
                AsmUtil.invokeStatic(insns, contribution.plan.helperInternalName(), src.name, helperDesc);
                insns.add(new InsnNode(AsmUtil.returnOpcode(returnType)));
                target.methods.add(m);
            }
        }
    }

    private record MethodContribution(MixinDefinition def, MixinPlan plan, MethodNode method) {
    }

    private record AccessorContribution(MixinDefinition def, MixinPlan plan,
                                        MixinDefinition.AccessorSpec spec) {
    }

    private static MethodNode findMethod(ClassNode cn, String name, String desc) {
        for (MethodNode m : cn.methods) {
            if (m.name.equals(name) && m.desc.equals(desc)) {
                return m;
            }
        }
        return null;
    }

    private static int[] paramSlots(Type[] args, boolean isStatic) {
        int[] slots = new int[args.length];
        int slot = isStatic ? 0 : 1;
        for (int i = 0; i < args.length; i++) {
            slots[i] = slot;
            slot += args[i].getSize();
        }
        return slots;
    }

    // ------------------------------------------------------------------
    // Method patching
    // ------------------------------------------------------------------

    private static final class MethodPatcher {
        final ClassNode target;
        final MethodNode method;
        final List<ResolvedOp> ops;
        final Type targetType;
        final ClassLoader loader;
        final boolean targetStatic;
        final Type[] targetArgs;
        final int[] targetArgSlots;
        final Type targetReturn;
        final List<AbstractInsnNode> original = new ArrayList<>();
        final Map<LabelNode, Integer> labelIndex = new LinkedHashMap<>();
        final Map<String, ShareSlot> shares = new LinkedHashMap<>();
        int nextLocal;
        AbstractInsnNode headAnchor;

        MethodPatcher(ClassNode target, MethodNode method, List<ResolvedOp> ops, Type targetType,
                      ClassLoader loader) {
            this.target = target;
            this.method = method;
            this.ops = ops;
            this.targetType = targetType;
            this.loader = loader;
            this.targetStatic = (method.access & ACC_STATIC) != 0;
            this.targetArgs = Type.getArgumentTypes(method.desc);
            this.targetArgSlots = paramSlots(targetArgs, targetStatic);
            this.targetReturn = Type.getReturnType(method.desc);
            int maxLocal = method.maxLocals;
            if (maxLocal == 0) {
                maxLocal = targetStatic ? 0 : 1;
                for (Type t : targetArgs) maxLocal += t.getSize();
                if (method.localVariables != null) {
                    for (LocalVariableNode lv : method.localVariables) {
                        maxLocal = Math.max(maxLocal, lv.index + Type.getType(lv.desc).getSize());
                    }
                }
            }
            this.nextLocal = maxLocal;
            snapshotOriginal();
            registerShares();
        }

        private void snapshotOriginal() {
            int idx = 0;
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                original.add(insn);
                if (insn instanceof LabelNode ln) {
                    labelIndex.put(ln, idx);
                }
                idx++;
            }
            // find constructor super() anchor
            if (method.name.equals("<init>")) {
                AbstractInsnNode afterSuper = null;
                for (AbstractInsnNode insn : original) {
                    if (insn instanceof MethodInsnNode m && m.getOpcode() == INVOKESPECIAL
                            && m.name.equals("<init>")
                            && (m.owner.equals(target.superName) || m.owner.equals(target.name))) {
                        afterSuper = m.getNext();
                        break;
                    }
                }
                headAnchor = afterSuper != null ? afterSuper : (original.isEmpty() ? null : original.get(0));
            } else {
                headAnchor = original.isEmpty() ? null : original.get(0);
            }
        }

        private void registerShares() {
            for (ResolvedOp op : ops) {
                for (ParamSpec p : op.handler.params) {
                    if (p.kind != ParamKind.SHARE) continue;
                    String key = shareKey(op, p.share);
                    Type underlying = shareUnderlyingType(p.type, op.context);
                    ShareSlot existing = shares.get(key);
                    if (existing != null) {
                        if (!existing.type().equals(underlying)) {
                            throw new MixtiException(op.context + ": @Share '" + p.share.value
                                    + "' used with conflicting types");
                        }
                        continue;
                    }
                    int slot = AsmUtil.newLocal(underlying, new int[]{nextLocal});
                    // recompute nextLocal manually
                    nextLocal += underlying.getSize();
                    shares.put(key, new ShareSlot(key, underlying, slot, new int[]{0}));
                }
            }
        }

        private String shareKey(ResolvedOp op, MixinDefinition.ShareSugar share) {
            String ns = share.namespace == null || share.namespace.isEmpty()
                    ? op.plan.definition().mixinInternalName : share.namespace;
            return ns + "|" + share.value;
        }

        private Type shareUnderlyingType(Type refType, String context) {
            return switch (refType.getInternalName()) {
                case "com/llamalad7/mixinextras/sugar/ref/LocalRef" -> OBJECT_TYPE;
                case "com/llamalad7/mixinextras/sugar/ref/LocalBooleanRef" -> BOOLEAN_TYPE;
                case "com/llamalad7/mixinextras/sugar/ref/LocalByteRef" -> Type.BYTE_TYPE;
                case "com/llamalad7/mixinextras/sugar/ref/LocalCharRef" -> Type.CHAR_TYPE;
                case "com/llamalad7/mixinextras/sugar/ref/LocalShortRef" -> Type.SHORT_TYPE;
                case "com/llamalad7/mixinextras/sugar/ref/LocalIntRef" -> Type.INT_TYPE;
                case "com/llamalad7/mixinextras/sugar/ref/LocalLongRef" -> Type.LONG_TYPE;
                case "com/llamalad7/mixinextras/sugar/ref/LocalFloatRef" -> Type.FLOAT_TYPE;
                case "com/llamalad7/mixinextras/sugar/ref/LocalDoubleRef" -> Type.DOUBLE_TYPE;
                default -> throw new MixtiException(context + ": unsupported @Share type "
                        + refType.getClassName());
            };
        }

        private String refInternalName(Type refType) {
            return switch (refType.getInternalName()) {
                case "com/llamalad7/mixinextras/sugar/ref/LocalRef" -> REFS + "$ObjectRef";
                case "com/llamalad7/mixinextras/sugar/ref/LocalBooleanRef" -> REFS + "$BooleanRef";
                case "com/llamalad7/mixinextras/sugar/ref/LocalByteRef" -> REFS + "$ByteRef";
                case "com/llamalad7/mixinextras/sugar/ref/LocalCharRef" -> REFS + "$CharRef";
                case "com/llamalad7/mixinextras/sugar/ref/LocalShortRef" -> REFS + "$ShortRef";
                case "com/llamalad7/mixinextras/sugar/ref/LocalIntRef" -> REFS + "$IntRef";
                case "com/llamalad7/mixinextras/sugar/ref/LocalLongRef" -> REFS + "$LongRef";
                case "com/llamalad7/mixinextras/sugar/ref/LocalFloatRef" -> REFS + "$FloatRef";
                case "com/llamalad7/mixinextras/sugar/ref/LocalDoubleRef" -> REFS + "$DoubleRef";
                default -> throw new MixtiException("Unsupported ref type " + refType);
            };
        }

        private InsnList shareInit() {
            InsnList init = new InsnList();
            for (ShareSlot slot : shares.values()) {
                if (slot.type().getSize() == 2 && slot.slot() == -1) {
                    throw new IllegalStateException();
                }
                AsmUtil.pushDefault(init, slot.type());
                AsmUtil.store(init, slot.type(), slot.slot());
            }
            return init;
        }

        private int alloc(Type type) {
            int slot = nextLocal;
            nextLocal += type.getSize();
            return slot;
        }

        void patch() {
            if (hasOp(MixinDefinition.Kind.WRAP_METHOD)) {
                patchWrapMethod();
                return;
            }
            if (hasOp(MixinDefinition.Kind.OVERWRITE)) {
                patchOverwrite();
                return;
            }
            method.instructions.insert(shareInit());
            patchInjectHeadAndVariables();
            patchReturns();
            patchConstants();
            patchInvocations();
        }

        private boolean hasOp(MixinDefinition.Kind kind) {
            for (ResolvedOp op : ops) {
                if (op.spec.kind == kind) return true;
            }
            return false;
        }

        private void patchWrapMethod() {
            List<ResolvedOp> wrapOps = new ArrayList<>();
            for (ResolvedOp op : ops) {
                if (op.spec.kind == MixinDefinition.Kind.WRAP_METHOD) wrapOps.add(op);
            }
            if (wrapOps.size() > 1 || ops.size() > 1) {
                throw new MixtiException(wrapOps.get(0).context
                        + ": @WrapMethod cannot be combined with other operations on the same method");
            }
            ResolvedOp op = wrapOps.get(0);
            String renamed = "mixti$original$" + op.plan.sequence() + "$" + method.name;
            MethodNode originalCopy = new MethodNode(
                    ACC_PRIVATE | ACC_SYNTHETIC | (targetStatic ? ACC_STATIC : 0),
                    renamed, method.desc, null,
                    method.exceptions == null ? null : method.exceptions.toArray(new String[0]));
            originalCopy.instructions = method.instructions;
            originalCopy.tryCatchBlocks = method.tryCatchBlocks;
            originalCopy.localVariables = method.localVariables;
            originalCopy.visibleLocalVariableAnnotations = method.visibleLocalVariableAnnotations;
            originalCopy.invisibleLocalVariableAnnotations = method.invisibleLocalVariableAnnotations;
            originalCopy.maxLocals = method.maxLocals;
            originalCopy.maxStack = method.maxStack;
            target.methods.add(originalCopy);

            method.instructions = new InsnList();
            method.tryCatchBlocks = new ArrayList<>();
            method.localVariables = null;
            method.visibleLocalVariableAnnotations = null;
            method.invisibleLocalVariableAnnotations = null;
            method.maxLocals = 0;
            method.maxStack = 0;
            method.instructions.add(shareInit());

            Type[] args = targetArgs;
            int[] slots = targetArgSlots;
            List<ValueSlot> normalSources = new ArrayList<>();
            for (int i = 0; i < args.length; i++) {
                normalSources.add(new ValueSlot(args[i], slots[i]));
            }
            // Operation is created lazily by the emitter.
            emitHandlerCall(method.instructions, op, normalSources, -1, null,
                    out -> emitBoundOperation(out, renamed, method.desc),
                    headAnchor, 0, null);
            if (targetReturn.getSort() == Type.VOID) {
                method.instructions.add(new InsnNode(RETURN));
            } else {
                method.instructions.add(new InsnNode(AsmUtil.returnOpcode(targetReturn)));
            }
        }

        private void emitBoundOperation(InsnList out, String renamed, String desc) {
            if (targetStatic) {
                out.add(new InsnNode(ACONST_NULL));
            } else {
                out.add(new VarInsnNode(ALOAD, 0));
            }
            out.add(new LdcInsnNode(targetType));
            out.add(new LdcInsnNode(renamed));
            out.add(new LdcInsnNode(desc));
            AsmUtil.pushBoolean(out, targetStatic);
            AsmUtil.invokeStatic(out, WRAP_SUPPORT, "createBound",
                    "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;Z)"
                            + "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;");
        }

        private void patchOverwrite() {
            List<ResolvedOp> overwriteOps = new ArrayList<>();
            for (ResolvedOp op : ops) {
                if (op.spec.kind == MixinDefinition.Kind.OVERWRITE) overwriteOps.add(op);
            }
            if (overwriteOps.size() > 1) {
                throw new MixtiException(overwriteOps.get(0).context + ": multiple @Overwrite handlers");
            }
            ResolvedOp op = overwriteOps.get(0);
            // If other operations also target this method, run them on the wrapper body afterwards.
            List<ResolvedOp> others = new ArrayList<>(ops);
            others.remove(op);
            method.instructions = new InsnList();
            method.tryCatchBlocks = new ArrayList<>();
            method.localVariables = null;
            method.visibleLocalVariableAnnotations = null;
            method.invisibleLocalVariableAnnotations = null;
            method.instructions.add(shareInit());
            List<ValueSlot> normalSources = new ArrayList<>();
            for (int i = 0; i < targetArgs.length; i++) {
                normalSources.add(new ValueSlot(targetArgs[i], targetArgSlots[i]));
            }
            emitHandlerCall(method.instructions, op, normalSources, -1, null, null, headAnchor, 0, null);
            if (targetReturn.getSort() == Type.VOID) {
                method.instructions.add(new InsnNode(RETURN));
            } else {
                method.instructions.add(new InsnNode(AsmUtil.returnOpcode(targetReturn)));
            }
            if (!others.isEmpty()) {
                throw new MixtiException(op.context
                        + ": @Overwrite cannot be combined with other operations on the same method");
            }
        }

        // -- HEAD and ModifyVariable -------------------------------------

        private void patchInjectHeadAndVariables() {
            if (headAnchor == null) return;
            for (ResolvedOp op : ops) {
                if (op.spec.kind == MixinDefinition.Kind.INJECT) {
                    for (MixinDefinition.AtSpec at : op.spec.ats) {
                        if (!"HEAD".equals(at.value)) continue;
                        InsnList code = new InsnList();
                        emitInjectHead(code, op, headAnchor);
                        method.instructions.insertBefore(headAnchor, code);
                    }
                } else if (op.spec.kind == MixinDefinition.Kind.MODIFY_VARIABLE) {
                    for (MixinDefinition.AtSpec at : op.spec.ats) {
                        if (!"HEAD".equals(at.value)) continue;
                        InsnList code = new InsnList();
                        emitModifyVariableHead(code, op, headAnchor);
                        method.instructions.insertBefore(headAnchor, code);
                    }
                }
            }
        }

        private void emitInjectHead(InsnList out, ResolvedOp op, AbstractInsnNode point) {
            ResolvedHandler handler = op.handler;
            int callbackSlot = -1;
            if (handler.callbackCount == 1) {
                callbackSlot = alloc(Type.getType(Object.class));
                emitCreateCallback(out, handler.callbackKind(), op.spec.cancellable,
                        targetReturn, false, -1, true);
                out.add(new VarInsnNode(ASTORE, callbackSlot));
            }
            List<ValueSlot> normals = injectNormalSources(handler);
            emitHandlerCall(out, op, normals, callbackSlot, null, null, point, indexOf(point), null);
            if (callbackSlot >= 0 && op.spec.cancellable) {
                LabelNode cont = new LabelNode();
                out.add(new VarInsnNode(ALOAD, callbackSlot));
                out.add(new MethodInsnNode(INVOKEVIRTUAL, callbackOwningClass(handler.callbackKind()),
                        "isCancelled", "()Z", false));
                out.add(new JumpInsnNode(IFEQ, cont));
                if (targetReturn.getSort() == Type.VOID) {
                    out.add(new InsnNode(RETURN));
                } else {
                    out.add(new VarInsnNode(ALOAD, callbackSlot));
                    out.add(new MethodInsnNode(INVOKEVIRTUAL, callbackReturningClass(handler.callbackKind()),
                            "getReturnValue", "()Ljava/lang/Object;", false));
                    AsmUtil.unbox(out, targetReturn);
                    out.add(new InsnNode(AsmUtil.returnOpcode(targetReturn)));
                }
                out.add(cont);
            }
        }

        private void emitModifyVariableHead(InsnList out, ResolvedOp op, AbstractInsnNode point) {
            ResolvedHandler handler = op.handler;
            if (handler.normalCount != 1) {
                throw new MixtiException(op.context + ": invalid @ModifyVariable handler");
            }
            Type paramType = firstNormalType(handler);
            int slot = resolveModifyVariableSlot(op, paramType, point);
            Type varType = variableTypeAtSlot(slot, paramType);
            if (!varType.equals(paramType)) {
                throw new MixtiException(op.context + ": @ModifyVariable variable type " + varType
                        + " does not match handler " + paramType);
            }
            if (!targetStatic && slot == 0) {
                throw new MixtiException(op.context + ": @ModifyVariable cannot modify 'this'");
            }
            int temp = alloc(varType);
            AsmUtil.load(out, varType, slot);
            AsmUtil.store(out, varType, temp);
            emitHandlerCall(out, op, List.of(new ValueSlot(varType, temp)), -1, null, null,
                    point, indexOf(point), null);
            AsmUtil.store(out, varType, slot);
        }

        private int resolveModifyVariableSlot(ResolvedOp op, Type handlerType, AbstractInsnNode point) {
            MixinDefinition.InjectionSpec spec = op.spec;
            if (spec.index >= 0) {
                return spec.index;
            }
            List<LocalCandidate> candidates = collectLocalCandidates(point, indexOf(point), spec.argsOnly, true);
            List<LocalCandidate> matches = new ArrayList<>();
            for (LocalCandidate c : candidates) {
                if (spec.argsOnly && c.slot == 0 && !targetStatic) continue;
                if (!typeMatches(c.type, handlerType)) continue;
                boolean nameOk = spec.names == null || spec.names.isEmpty() || spec.names.contains(c.name);
                if (!nameOk) continue;
                matches.add(c);
            }
            if (matches.isEmpty()) {
                throw new MixtiException(op.context + ": @ModifyVariable could not find a matching local/argument");
            }
            int ordinal = spec.ordinal >= 0 ? spec.ordinal : 0;
            if (ordinal >= matches.size()) {
                throw new MixtiException(op.context + ": @ModifyVariable ordinal " + ordinal + " out of range");
            }
            return matches.get(ordinal).slot;
        }

        private Type variableTypeAtSlot(int slot, Type fallback) {
            if (!targetStatic) {
                if (slot == 0) return targetType;
                for (int i = 0; i < targetArgs.length; i++) {
                    if (targetArgSlots[i] == slot) return targetArgs[i];
                }
            } else {
                for (int i = 0; i < targetArgs.length; i++) {
                    if (targetArgSlots[i] == slot) return targetArgs[i];
                }
            }
            if (method.localVariables != null) {
                for (LocalVariableNode lv : method.localVariables) {
                    if (lv.index == slot) {
                        return Type.getType(lv.desc);
                    }
                }
            }
            return fallback;
        }

        // -- RETURNs -------------------------------------------------------

        private void patchReturns() {
            int lastReturnIndex = -1;
            for (int i = 0; i < original.size(); i++) {
                AbstractInsnNode insn = original.get(i);
                if (isReturnInsn(insn)) lastReturnIndex = i;
            }
            for (int i = 0; i < original.size(); i++) {
                AbstractInsnNode node = original.get(i);
                if (!isReturnInsn(node)) continue;
                List<ResolvedOp> actions = new ArrayList<>();
                for (ResolvedOp op : ops) {
                    if (op.spec.kind == MixinDefinition.Kind.INJECT) {
                        for (MixinDefinition.AtSpec at : op.spec.ats) {
                            if (at.value.equals("RETURN") || (at.value.equals("TAIL") && i == lastReturnIndex)) {
                                actions.add(op);
                                break;
                            }
                        }
                    } else if (op.spec.kind == MixinDefinition.Kind.MODIFY_RETURN_VALUE) {
                        for (MixinDefinition.AtSpec at : op.spec.ats) {
                            if (at.value.equals("RETURN") || (at.value.equals("TAIL") && i == lastReturnIndex)) {
                                actions.add(op);
                                break;
                            }
                        }
                    }
                }
                if (actions.isEmpty()) continue;
                emitReturnActions(node, actions);
            }
        }

        private void emitReturnActions(AbstractInsnNode returnNode, List<ResolvedOp> actions) {
            if (targetReturn.getSort() == Type.VOID) {
                for (ResolvedOp op : actions) {
                    if (op.spec.kind == MixinDefinition.Kind.MODIFY_RETURN_VALUE) continue;
                    InsnList code = new InsnList();
                    int callbackSlot = -1;
                    if (op.handler.callbackCount == 1) {
                        callbackSlot = alloc(Type.getType(Object.class));
                        emitCreateCallback(code, op.handler.callbackKind(), op.spec.cancellable,
                                targetReturn, false, -1, true);
                        code.add(new VarInsnNode(ASTORE, callbackSlot));
                    }
                    emitHandlerCall(code, op, injectNormalSources(op.handler), callbackSlot,
                            null, null, returnNode, indexOf(returnNode), null);
                    method.instructions.insertBefore(returnNode, code);
                }
                return;
            }
            int retSlot = alloc(targetReturn);
            method.instructions.insertBefore(returnNode,
                    new InsnList() {{
                        AsmUtil.store(this, targetReturn, retSlot);
                    }});
            for (ResolvedOp op : actions) {
                InsnList code = new InsnList();
                if (op.spec.kind == MixinDefinition.Kind.INJECT) {
                    if (op.handler.callbackCount == 1) {
                        int callbackSlot = alloc(Type.getType(Object.class));
                        emitCreateCallback(code, op.handler.callbackKind(), op.spec.cancellable,
                                targetReturn, true, retSlot, false);
                        code.add(new VarInsnNode(ASTORE, callbackSlot));
                        emitHandlerCall(code, op, injectNormalSources(op.handler), callbackSlot,
                                null, null, returnNode, indexOf(returnNode), null);
                        LabelNode override = new LabelNode();
                        LabelNode keep = new LabelNode();
                        code.add(new VarInsnNode(ALOAD, callbackSlot));
                        code.add(new MethodInsnNode(INVOKEVIRTUAL,
                                callbackOwningClass(op.handler.callbackKind()),
                                "isCancelled", "()Z", false));
                        code.add(new JumpInsnNode(IFNE, override));
                        if (op.handler.callbackKind() == CallbackKind.OUR_RET) {
                            code.add(new VarInsnNode(ALOAD, callbackSlot));
                            code.add(new MethodInsnNode(INVOKEVIRTUAL, OUR_CIR,
                                    "isReturnValueSet", "()Z", false));
                            code.add(new JumpInsnNode(IFEQ, keep));
                        }
                        code.add(override);
                        code.add(new VarInsnNode(ALOAD, callbackSlot));
                        code.add(new MethodInsnNode(INVOKEVIRTUAL,
                                callbackReturningClass(op.handler.callbackKind()),
                                "getReturnValue", "()Ljava/lang/Object;", false));
                        AsmUtil.unbox(code, targetReturn);
                        AsmUtil.store(code, targetReturn, retSlot);
                        code.add(keep);
                    } else {
                        emitHandlerCall(code, op, injectNormalSources(op.handler), -1,
                                null, null, returnNode, indexOf(returnNode), null);
                    }
                } else if (op.spec.kind == MixinDefinition.Kind.MODIFY_RETURN_VALUE) {
                    emitHandlerCall(code, op, List.of(new ValueSlot(targetReturn, retSlot)), -1,
                            null, null, returnNode, indexOf(returnNode), null);
                    AsmUtil.store(code, targetReturn, retSlot);
                }
                method.instructions.insertBefore(returnNode, code);
            }
            InsnList load = new InsnList();
            AsmUtil.load(load, targetReturn, retSlot);
            method.instructions.insertBefore(returnNode, load);
        }

        private List<ValueSlot> injectNormalSources(ResolvedHandler handler) {
            List<ValueSlot> sources = new ArrayList<>();
            for (int i = 0; i < handler.normalCount; i++) {
                sources.add(new ValueSlot(targetArgs[i], targetArgSlots[i]));
            }
            return sources;
        }

        private boolean isReturnInsn(AbstractInsnNode insn) {
            if (!(insn instanceof InsnNode)) return false;
            int op = insn.getOpcode();
            return op >= IRETURN && op <= RETURN;
        }

        // -- ModifyConstant ------------------------------------------------

        private void patchConstants() {
            for (ResolvedOp op : ops) {
                if (op.spec.kind != MixinDefinition.Kind.MODIFY_CONSTANT) continue;
                Map<MixinDefinition.ConstantSpec, Integer> counts = new IdentityHashMap<>();
                for (AbstractInsnNode node : original) {
                    ConstantInfo ci = constantInfo(node);
                    if (ci == null) continue;
                    for (MixinDefinition.ConstantSpec cs : op.spec.constants) {
                        if (!constantMatches(cs, ci)) continue;
                        if (!firstNormalType(op.handler).equals(ci.type)) {
                            throw new MixtiException(op.context + ": @ModifyConstant type "
                                    + firstNormalType(op.handler).getDescriptor()
                                    + " does not match constant type " + ci.type.getDescriptor());
                        }
                        int count = counts.getOrDefault(cs, 0);
                        counts.put(cs, count + 1);
                        if (cs.ordinal >= 0 && count != cs.ordinal) continue;
                        Type type = ci.type;
                        InsnList code = new InsnList();
                        int temp = alloc(type);
                        ci.emit(code);
                        AsmUtil.store(code, type, temp);
                        emitHandlerCall(code, op, List.of(new ValueSlot(type, temp)), -1, null,
                                null, node, indexOf(node), null);
                        method.instructions.insertBefore(node, code);
                        method.instructions.remove(node);
                        break;
                    }
                }
            }
        }

        private record ConstantInfo(Type type, Object value, AbstractInsnNode node) {
            void emit(InsnList out) {
                if (node instanceof LdcInsnNode ldc) {
                    out.add(new LdcInsnNode(ldc.cst));
                } else if (node instanceof IntInsnNode ii) {
                    out.add(new IntInsnNode(ii.getOpcode(), ii.operand));
                } else if (node instanceof InsnNode in) {
                    out.add(new InsnNode(in.getOpcode()));
                }
            }
        }

        private ConstantInfo constantInfo(AbstractInsnNode node) {
            if (node instanceof LdcInsnNode ldc) {
                Object c = ldc.cst;
                if (c instanceof Integer) return new ConstantInfo(Type.INT_TYPE, c, node);
                if (c instanceof Long) return new ConstantInfo(Type.LONG_TYPE, c, node);
                if (c instanceof Float) return new ConstantInfo(Type.FLOAT_TYPE, c, node);
                if (c instanceof Double) return new ConstantInfo(Type.DOUBLE_TYPE, c, node);
                if (c instanceof String) return new ConstantInfo(STRING_TYPE, c, node);
                if (c instanceof Type t) return new ConstantInfo(CLASS_TYPE, t, node);
                return null;
            }
            if (node instanceof IntInsnNode ii && (ii.getOpcode() == BIPUSH || ii.getOpcode() == SIPUSH)) {
                return new ConstantInfo(Type.INT_TYPE, ii.operand, node);
            }
            if (node instanceof InsnNode in) {
                int op = in.getOpcode();
                if (op >= ICONST_M1 && op <= ICONST_5) {
                    return new ConstantInfo(Type.INT_TYPE, op - ICONST_0, node);
                }
                if (op == LCONST_0 || op == LCONST_1) {
                    return new ConstantInfo(Type.LONG_TYPE, (long) (op - LCONST_0), node);
                }
                if (op == FCONST_0 || op == FCONST_1 || op == FCONST_2) {
                    return new ConstantInfo(Type.FLOAT_TYPE, (float) (op - FCONST_0), node);
                }
                if (op == DCONST_0 || op == DCONST_1) {
                    return new ConstantInfo(Type.DOUBLE_TYPE, (double) (op - DCONST_0), node);
                }
                if (op == ACONST_NULL) {
                    return new ConstantInfo(OBJECT_TYPE, null, node);
                }
            }
            return null;
        }

        private boolean constantMatches(MixinDefinition.ConstantSpec spec, ConstantInfo info) {
            if (spec.nullValue) return info.value == null;
            if (spec.hasInt) return info.value instanceof Integer i && i == spec.intValue;
            if (spec.hasLong) return info.value instanceof Long l && l == spec.longValue;
            if (spec.hasFloat) return info.value instanceof Float f && f == spec.floatValue;
            if (spec.hasDouble) return info.value instanceof Double d && d == spec.doubleValue;
            if (spec.hasString) return spec.stringValue.equals(info.value);
            if (spec.hasClass) return spec.classValue.equals(info.value);
            return false;
        }

        // -- Invocation-target operations ----------------------------------

        private void patchInvocations() {
            Map<MethodInsnNode, List<InvocationAction>> actionsByNode = new IdentityHashMap<>();
            for (ResolvedOp op : ops) {
                collectInvocationActions(op, actionsByNode);
            }
            for (AbstractInsnNode raw : original) {
                if (!(raw instanceof MethodInsnNode invoke)) continue;
                List<InvocationAction> actions = actionsByNode.get(invoke);
                if (actions == null || actions.isEmpty()) continue;
                applyInvocationActions(invoke, actions);
            }
        }

        private void collectInvocationActions(ResolvedOp op, Map<MethodInsnNode, List<InvocationAction>> map) {
            MixinDefinition.InjectionSpec spec = op.spec;
            for (MixinDefinition.AtSpec at : spec.ats) {
                if (!at.value.equals("INVOKE")) continue;
                InvokePattern pattern = parseInvokePattern(at, op.context);
                int count = 0;
                int matched = 0;
                for (AbstractInsnNode raw : original) {
                    if (!(raw instanceof MethodInsnNode inv)) continue;
                    if (!pattern.matches(inv)) continue;
                    int cur = count++;
                    if (at.ordinal >= 0 && cur != at.ordinal) continue;
                    matched++;
                    List<InvocationAction> list = map.computeIfAbsent(inv, k -> new ArrayList<>());
                    list.add(new InvocationAction(op, at, pattern));
                }
                if (matched == 0) {
                    throw new MixtiException(op.context + ": @" + spec.kind + " injection point did not match any invocation of "
                            + pattern.owner + "." + pattern.name + pattern.desc);
                }
                if (at.ordinal >= 0 && matched == 0) {
                    throw new MixtiException(op.context + ": ordinal " + at.ordinal + " not found for "
                            + pattern.owner + "." + pattern.name + pattern.desc);
                }
            }
        }

        private record InvocationAction(ResolvedOp op, MixinDefinition.AtSpec at, InvokePattern pattern) {
        }

        private void applyInvocationActions(MethodInsnNode invoke, List<InvocationAction> actions) {
            List<InvocationAction> beforeInjects = new ArrayList<>();
            List<InvocationAction> afterInjects = new ArrayList<>();
            List<InvocationAction> primaries = new ArrayList<>();
            for (InvocationAction action : actions) {
                if (action.op.spec.kind == MixinDefinition.Kind.INJECT) {
                    if (action.at.shift.equals("AFTER")) {
                        afterInjects.add(action);
                    } else {
                        beforeInjects.add(action);
                    }
                } else {
                    primaries.add(action);
                }
            }
            if (primaries.size() > 1) {
                throw new MixtiException(primaries.get(0).op.context
                        + ": multiple operations target the same invocation");
            }
            InsnList replacement = new InsnList();
            if (primaries.isEmpty()) {
                replacement.add(copyInvoke(invoke));
            } else {
                InvocationAction primary = primaries.get(0);
                emitPrimaryInvocationReplacement(replacement, invoke, primary);
            }

            Type invokeReturn = Type.getMethodType(invoke.desc).getReturnType();
            Type[] invokeArgs = Type.getMethodType(invoke.desc).getArgumentTypes();
            boolean invokeStatic = invoke.getOpcode() == INVOKESTATIC;
            List<Type> operandTypes = new ArrayList<>();
            if (!invokeStatic) {
                operandTypes.add(Type.getObjectType(invoke.owner));
            }
            Collections.addAll(operandTypes, invokeArgs);

            InsnList all = new InsnList();
            boolean spillBefore = false;
            for (InvocationAction action : beforeInjects) {
                if (action.op.spec.cancellable) {
                    spillBefore = true;
                    break;
                }
            }
            List<Integer> beforeSlots = spillBefore ? spillOperands(all, operandTypes) : null;
            for (InvocationAction action : beforeInjects) {
                InsnList code = new InsnList();
                emitInvokeInject(code, action.op, invoke, null);
                all.add(code);
            }
            if (spillBefore) {
                loadOperands(all, operandTypes, beforeSlots);
            }
            all.add(replacement);
            Type preservedAfter = invokeReturn.getSort() == Type.VOID ? null : invokeReturn;
            for (InvocationAction action : afterInjects) {
                InsnList code = new InsnList();
                emitInvokeInject(code, action.op, invoke, preservedAfter);
                all.add(code);
            }
            method.instructions.insertBefore(invoke, all);
            method.instructions.remove(invoke);
        }

        private void emitInvokeInject(InsnList out, ResolvedOp op, AbstractInsnNode point,
                                      Type preservedStackType) {
            ResolvedHandler handler = op.handler;
            int preservedSlot = -1;
            if (op.spec.cancellable && preservedStackType != null) {
                preservedSlot = alloc(preservedStackType);
                AsmUtil.store(out, preservedStackType, preservedSlot);
            }
            int callbackSlot = -1;
            if (handler.callbackCount == 1) {
                callbackSlot = alloc(OBJECT_TYPE);
                emitCreateCallback(out, handler.callbackKind(), op.spec.cancellable,
                        targetReturn, false, -1, true);
                out.add(new VarInsnNode(ASTORE, callbackSlot));
            }
            List<ValueSlot> normals = injectNormalSources(handler);
            emitHandlerCall(out, op, normals, callbackSlot, null, null, point, indexOf(point), null);
            if (op.spec.cancellable) {
                LabelNode cont = new LabelNode();
                out.add(new VarInsnNode(ALOAD, callbackSlot));
                out.add(new MethodInsnNode(INVOKEVIRTUAL, callbackOwningClass(handler.callbackKind()),
                        "isCancelled", "()Z", false));
                out.add(new JumpInsnNode(IFEQ, cont));
                if (targetReturn.getSort() == Type.VOID) {
                    out.add(new InsnNode(RETURN));
                } else {
                    out.add(new VarInsnNode(ALOAD, callbackSlot));
                    out.add(new MethodInsnNode(INVOKEVIRTUAL,
                            callbackReturningClass(handler.callbackKind()),
                            "getReturnValue", "()Ljava/lang/Object;", false));
                    AsmUtil.unbox(out, targetReturn);
                    out.add(new InsnNode(AsmUtil.returnOpcode(targetReturn)));
                }
                out.add(cont);
            }
            if (preservedSlot >= 0) {
                AsmUtil.load(out, preservedStackType, preservedSlot);
            }
        }

        private void emitPrimaryInvocationReplacement(InsnList out, MethodInsnNode invoke,
                                                      InvocationAction action) {
            ResolvedOp op = action.op;
            MixinDefinition.Kind kind = op.spec.kind;
            boolean invokeStatic = invoke.getOpcode() == INVOKESTATIC;
            Type methodType = Type.getMethodType(invoke.desc);
            Type[] args = methodType.getArgumentTypes();
            Type retType = methodType.getReturnType();
            List<Type> operandTypes = new ArrayList<>();
            if (!invokeStatic) {
                operandTypes.add(Type.getObjectType(invoke.owner));
            }
            Collections.addAll(operandTypes, args);

            switch (kind) {
                case REDIRECT -> emitRedirect(out, op, invoke, operandTypes, invokeStatic);
                case WRAP_OPERATION -> emitWrapOperation(out, op, invoke, operandTypes, invokeStatic);
                case WRAP_WITH_CONDITION -> emitWrapWithCondition(out, op, invoke, operandTypes, invokeStatic);
                case MODIFY_EXPRESSION_VALUE -> emitModifyExpressionValue(out, op, invoke, retType);
                case MODIFY_RECEIVER -> emitModifyReceiver(out, op, invoke, operandTypes, invokeStatic);
                case MODIFY_ARG -> emitModifyArg(out, op, invoke, args, invokeStatic);
                case MODIFY_ARGS -> emitModifyArgs(out, op, invoke, args, invokeStatic);
                default -> throw new MixtiException(op.context + ": unsupported invocation operation " + kind);
            }
        }

        private List<Integer> spillOperands(InsnList out, List<Type> operandTypes) {
            int n = operandTypes.size();
            int[] slots = new int[n];
            for (int i = 0; i < n; i++) slots[i] = alloc(operandTypes.get(i));
            for (int i = n - 1; i >= 0; i--) {
                AsmUtil.store(out, operandTypes.get(i), slots[i]);
            }
            List<Integer> result = new ArrayList<>(n);
            for (int s : slots) result.add(s);
            return result;
        }

        private void loadOperands(InsnList out, List<Type> types, List<Integer> slots) {
            for (int i = 0; i < types.size(); i++) {
                AsmUtil.load(out, types.get(i), slots.get(i));
            }
        }

        private void validateOperandParams(ResolvedOp op, List<Type> operandTypes) {
            ResolvedHandler h = op.handler;
            if (h.normalCount != operandTypes.size()) {
                throw new MixtiException(op.context + ": @" + op.spec.kind + " handler takes "
                        + h.normalCount + " parameters but invocation has " + operandTypes.size() + " operands");
            }
            int idx = 0;
            for (ParamSpec p : h.params) {
                if (p.kind != ParamKind.NORMAL) continue;
                Type actual = operandTypes.get(idx);
                if (!referenceCompatible(actual, p.type) && !actual.equals(p.type)) {
                    throw new MixtiException(op.context + ": handler parameter " + idx + " type "
                            + p.type.getDescriptor() + " does not match operand " + actual.getDescriptor());
                }
                idx++;
            }
        }

        private boolean referenceCompatible(Type actual, Type param) {
            return actual.getSort() == Type.OBJECT && param.getSort() == Type.OBJECT;
        }

        private void emitRedirect(InsnList out, ResolvedOp op, MethodInsnNode invoke,
                                  List<Type> operandTypes, boolean invokeStatic) {
            validateOperandParams(op, operandTypes);
            Type retType = Type.getMethodType(invoke.desc).getReturnType();
            if (!op.handler.returnType.equals(retType)) {
                throw new MixtiException(op.context + ": @Redirect return type mismatch");
            }
            List<Integer> slots = spillOperands(out, operandTypes);
            List<ValueSlot> sources = new ArrayList<>();
            for (int i = 0; i < operandTypes.size(); i++) {
                sources.add(new ValueSlot(operandTypes.get(i), slots.get(i)));
            }
            emitHandlerCall(out, op, sources, -1, null, null, invoke, indexOf(invoke), null);
        }

        private void emitWrapOperation(InsnList out, ResolvedOp op, MethodInsnNode invoke,
                                       List<Type> operandTypes, boolean invokeStatic) {
            validateOperandParams(op, operandTypes);
            Type retType = Type.getMethodType(invoke.desc).getReturnType();
            if (!op.handler.returnType.equals(retType)) {
                throw new MixtiException(op.context + ": @WrapOperation return type mismatch");
            }
            List<Integer> slots = spillOperands(out, operandTypes);
            List<ValueSlot> sources = new ArrayList<>();
            for (int i = 0; i < operandTypes.size(); i++) {
                sources.add(new ValueSlot(operandTypes.get(i), slots.get(i)));
            }
            emitHandlerCall(out, op, sources, -1, null, o -> {
                o.add(new LdcInsnNode(Type.getObjectType(invoke.owner)));
                o.add(new LdcInsnNode(invoke.name));
                o.add(new LdcInsnNode(invoke.desc));
                AsmUtil.pushBoolean(o, invokeStatic);
                AsmUtil.invokeStatic(o, WRAP_SUPPORT, "create",
                        "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;Z)"
                                + "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;");
            }, invoke, indexOf(invoke), null);
        }

        private void emitWrapWithCondition(InsnList out, ResolvedOp op, MethodInsnNode invoke,
                                          List<Type> operandTypes, boolean invokeStatic) {
            validateOperandParams(op, operandTypes);
            Type retType = Type.getMethodType(invoke.desc).getReturnType();
            List<Integer> slots = spillOperands(out, operandTypes);
            List<ValueSlot> sources = new ArrayList<>();
            for (int i = 0; i < operandTypes.size(); i++) {
                sources.add(new ValueSlot(operandTypes.get(i), slots.get(i)));
            }
            emitHandlerCall(out, op, sources, -1, null, null, invoke, indexOf(invoke), null);
            LabelNode skip = new LabelNode();
            out.add(new JumpInsnNode(IFEQ, skip));
            loadOperands(out, operandTypes, slots);
            out.add(copyInvoke(invoke));
            if (retType.getSort() == Type.VOID) {
                out.add(skip);
            } else {
                LabelNode end = new LabelNode();
                out.add(new JumpInsnNode(GOTO, end));
                out.add(skip);
                AsmUtil.pushDefault(out, retType);
                out.add(end);
            }
        }

        private void emitModifyExpressionValue(InsnList out, ResolvedOp op, MethodInsnNode invoke, Type retType) {
            if (retType.getSort() == Type.VOID) {
                throw new MixtiException(op.context + ": @ModifyExpressionValue cannot target void expression");
            }
            ResolvedHandler h = op.handler;
            Type p0 = firstNormalType(h);
            if (!p0.equals(retType) || !h.returnType.equals(retType)) {
                throw new MixtiException(op.context + ": @ModifyExpressionValue type mismatch");
            }
            out.add(copyInvoke(invoke));
            int temp = alloc(retType);
            AsmUtil.store(out, retType, temp);
            emitHandlerCall(out, op, List.of(new ValueSlot(retType, temp)), -1, null, null, invoke, indexOf(invoke), null);
        }

        private void emitModifyReceiver(InsnList out, ResolvedOp op, MethodInsnNode invoke,
                                        List<Type> operandTypes, boolean invokeStatic) {
            if (invokeStatic) {
                throw new MixtiException(op.context + ": @ModifyReceiver requires a non-static invocation");
            }
            ResolvedHandler h = op.handler;
            Type receiverType = operandTypes.get(0);
            Type p0 = firstNormalType(h);
            if (h.normalCount != 1) {
                throw new MixtiException(op.context + ": @ModifyReceiver handler needs one param");
            }
            List<Integer> slots = spillOperands(out, operandTypes);
            emitHandlerCall(out, op, List.of(new ValueSlot(receiverType, slots.get(0))), -1, null, null,
                    invoke, indexOf(invoke), null);
            AsmUtil.store(out, h.returnType, slots.get(0));
            // load replaced receiver using handler return type then rest args
            AsmUtil.load(out, h.returnType, slots.get(0));
            for (int i = 1; i < operandTypes.size(); i++) {
                AsmUtil.load(out, operandTypes.get(i), slots.get(i));
            }
            out.add(copyInvoke(invoke));
        }

        private void emitModifyArg(InsnList out, ResolvedOp op, MethodInsnNode invoke,
                                   Type[] args, boolean invokeStatic) {
            ResolvedHandler h = op.handler;
            Type targetArgType = firstNormalType(h);
            if (!h.returnType.equals(targetArgType)) {
                throw new MixtiException(op.context + ": @ModifyArg return type mismatch");
            }
            int argIndex = op.spec.index;
            if (argIndex < 0) {
                argIndex = -1;
                for (int i = 0; i < args.length; i++) {
                    if (args[i].equals(targetArgType)) {
                        argIndex = i;
                        break;
                    }
                }
                if (argIndex < 0) {
                    throw new MixtiException(op.context + ": @ModifyArg could not infer argument index");
                }
            }
            if (argIndex < 0 || argIndex >= args.length) {
                throw new MixtiException(op.context + ": @ModifyArg index " + argIndex + " out of range");
            }
            if (!args[argIndex].equals(targetArgType)) {
                throw new MixtiException(op.context + ": @ModifyArg type mismatch at index " + argIndex);
            }
            List<Type> operandTypes = new ArrayList<>();
            if (!invokeStatic) operandTypes.add(Type.getObjectType(invoke.owner));
            Collections.addAll(operandTypes, args);
            List<Integer> slots = spillOperands(out, operandTypes);
            int operandIndex = (invokeStatic ? 0 : 1) + argIndex;
            emitHandlerCall(out, op, List.of(new ValueSlot(targetArgType, slots.get(operandIndex))),
                    -1, null, null, invoke, indexOf(invoke), null);
            AsmUtil.store(out, h.returnType, slots.get(operandIndex));
            loadOperands(out, operandTypes, slots);
            out.add(copyInvoke(invoke));
        }

        private void emitModifyArgs(InsnList out, ResolvedOp op, MethodInsnNode invoke,
                                    Type[] args, boolean invokeStatic) {
            List<Type> operandTypes = new ArrayList<>();
            if (!invokeStatic) operandTypes.add(Type.getObjectType(invoke.owner));
            Collections.addAll(operandTypes, args);
            List<Integer> slots = spillOperands(out, operandTypes);
            int firstArgOperand = invokeStatic ? 0 : 1;
            int arrSlot = alloc(Type.getType(Object[].class));
            AsmUtil.pushInt(out, args.length);
            out.add(new TypeInsnNode(ANEWARRAY, AsmUtil.OBJECT));
            out.add(new VarInsnNode(ASTORE, arrSlot));
            for (int i = 0; i < args.length; i++) {
                out.add(new VarInsnNode(ALOAD, arrSlot));
                AsmUtil.pushInt(out, i);
                AsmUtil.load(out, args[i], slots.get(firstArgOperand + i));
                AsmUtil.box(out, args[i]);
                out.add(new InsnNode(AASTORE));
            }
            String argsInternal = "io/mikaple/mixti/internal/MixtiArgs";
            out.add(new TypeInsnNode(NEW, argsInternal));
            out.add(new InsnNode(DUP));
            out.add(new VarInsnNode(ALOAD, arrSlot));
            AsmUtil.invokeSpecial(out, argsInternal, "<init>", "([Ljava/lang/Object;)V");
            int argsObjSlot = alloc(Type.getObjectType(ARGS_TYPE));
            out.add(new VarInsnNode(ASTORE, argsObjSlot));
            emitHandlerCall(out, op, List.of(new ValueSlot(Type.getObjectType(ARGS_TYPE), argsObjSlot)),
                    -1, null, null, invoke, indexOf(invoke), null);
            if (!invokeStatic) {
                AsmUtil.load(out, operandTypes.get(0), slots.get(0));
            }
            for (int i = 0; i < args.length; i++) {
                out.add(new VarInsnNode(ALOAD, argsObjSlot));
                AsmUtil.pushInt(out, i);
                out.add(new MethodInsnNode(INVOKEVIRTUAL, ARGS_TYPE, "get", "(I)Ljava/lang/Object;", false));
                AsmUtil.unbox(out, args[i]);
            }
            out.add(copyInvoke(invoke));
        }

        private MethodInsnNode copyInvoke(MethodInsnNode invoke) {
            return new MethodInsnNode(invoke.getOpcode(), invoke.owner, invoke.name, invoke.desc, invoke.itf);
        }

        // -- Handler call emission ----------------------------------------

        private interface OperationEmitter {
            void emit(InsnList out);
        }

        private void emitHandlerCall(InsnList out, ResolvedOp op, List<ValueSlot> normalSources,
                                     int callbackSlot, OperationEmitter ignored, OperationEmitter operationEmitter,
                                     AbstractInsnNode point, int pointIndex, Object unused) {
            ResolvedHandler handler = op.handler;
            if (handler.handlerInstance) {
                if (targetStatic) {
                    throw new MixtiException(op.context + ": instance handler cannot target static method");
                }
                out.add(new VarInsnNode(ALOAD, 0));
            }
            List<ShareRestore> restores = new ArrayList<>();
            for (ParamSpec p : handler.params) {
                switch (p.kind) {
                    case NORMAL -> {
                        ValueSlot src = normalSources.get(p.normalIndex);
                        AsmUtil.load(out, p.type, src.slot);
                    }
                    case CALLBACK -> out.add(new VarInsnNode(ALOAD, callbackSlot));
                    case OPERATION -> {
                        if (operationEmitter == null) {
                            throw new MixtiException(op.context + ": missing Operation emitter");
                        }
                        operationEmitter.emit(out);
                    }
                    case LOCAL -> {
                        int slot = resolveLocal(op, p.local, p.type, point, pointIndex);
                        AsmUtil.load(out, p.type, slot);
                    }
                    case SHARE -> {
                        String key = shareKey(op, p.share);
                        ShareSlot share = shares.get(key);
                        Type underlying = share.type();
                        String refInternal = refInternalName(p.type);
                        Type refType = Type.getObjectType(refInternal);
                        int refSlot = alloc(refType);
                        out.add(new TypeInsnNode(NEW, refInternal));
                        out.add(new InsnNode(DUP));
                        AsmUtil.load(out, underlying, share.slot());
                        out.add(new MethodInsnNode(INVOKESPECIAL, refInternal, "<init>",
                                Type.getMethodDescriptor(VOID_TYPE, underlying), false));
                        out.add(new VarInsnNode(ASTORE, refSlot));
                        out.add(new VarInsnNode(ALOAD, refSlot));
                        restores.add(new ShareRestore(refInternal, refSlot, underlying, share.slot()));
                    }
                }
            }
            AsmUtil.invokeStatic(out, handler.helperInternal, handler.helperMethodName, handler.helperMethodDesc);
            for (ShareRestore r : restores) {
                out.add(new VarInsnNode(ALOAD, r.refSlot));
                out.add(new MethodInsnNode(INVOKEVIRTUAL, r.refInternal, "get",
                        Type.getMethodDescriptor(r.underlying), false));
                AsmUtil.store(out, r.underlying, r.shareSlot);
            }
        }

        private record ShareRestore(String refInternal, int refSlot, Type underlying, int shareSlot) {
        }

        private void emitCreateCallback(InsnList out, CallbackKind kind, boolean cancellable,
                                        Type targetReturn, boolean hasValue, int valueSlot,
                                        boolean defaultIfNoValue) {
            switch (kind) {
                case OUR_VOID -> {
                    out.add(new TypeInsnNode(NEW, OUR_CI));
                    out.add(new InsnNode(DUP));
                    AsmUtil.pushBoolean(out, cancellable);
                    out.add(new MethodInsnNode(INVOKESPECIAL, OUR_CI, "<init>", "(Z)V", false));
                }
                case OUR_RET -> {
                    out.add(new TypeInsnNode(NEW, OUR_CIR));
                    out.add(new InsnNode(DUP));
                    if (hasValue) {
                        AsmUtil.load(out, targetReturn, valueSlot);
                        AsmUtil.box(out, targetReturn);
                    } else {
                        AsmUtil.pushBoxedDefault(out, targetReturn);
                    }
                    AsmUtil.pushBoolean(out, cancellable);
                    out.add(new MethodInsnNode(INVOKESPECIAL, OUR_CIR, "<init>",
                            "(Ljava/lang/Object;Z)V", false));
                }
                case SPONGE_VOID -> {
                    out.add(new TypeInsnNode(NEW, SPONGE_CI));
                    out.add(new InsnNode(DUP));
                    out.add(new LdcInsnNode("mixti"));
                    AsmUtil.pushBoolean(out, cancellable);
                    out.add(new MethodInsnNode(INVOKESPECIAL, SPONGE_CI, "<init>",
                            "(Ljava/lang/String;Z)V", false));
                }
                case SPONGE_RET -> {
                    out.add(new TypeInsnNode(NEW, SPONGE_CIR));
                    out.add(new InsnNode(DUP));
                    out.add(new LdcInsnNode("mixti"));
                    AsmUtil.pushBoolean(out, cancellable);
                    if (hasValue) {
                        AsmUtil.load(out, targetReturn, valueSlot);
                        AsmUtil.box(out, targetReturn);
                    } else {
                        AsmUtil.pushBoxedDefault(out, targetReturn);
                    }
                    out.add(new MethodInsnNode(INVOKESPECIAL, SPONGE_CIR, "<init>",
                            "(Ljava/lang/String;ZLjava/lang/Object;)V", false));
                }
            }
        }

        private String callbackOwningClass(CallbackKind kind) {
            return switch (kind) {
                case OUR_VOID, OUR_RET -> OUR_CI;
                case SPONGE_VOID, SPONGE_RET -> SPONGE_CI;
            };
        }

        private String callbackReturningClass(CallbackKind kind) {
            return switch (kind) {
                case OUR_VOID, OUR_RET -> OUR_CIR;
                case SPONGE_VOID, SPONGE_RET -> SPONGE_CIR;
            };
        }

        // -- @Local resolution --------------------------------------------

        private record LocalCandidate(int slot, Type type, String name, int start, int end) {
        }

        private int indexOf(AbstractInsnNode node) {
            return original.indexOf(node);
        }

        private int resolveLocal(ResolvedOp op, MixinDefinition.LocalSugar sugar, Type paramType,
                                 AbstractInsnNode point, int pointIndex) {
            Type expected = sugar.explicitType != null ? sugar.explicitType : paramType;
            if (!expected.equals(paramType) && sugar.explicitType != null) {
                // handler parameter type is authoritative for loading, but filter on explicit type
            }
            List<LocalCandidate> candidates = collectLocalCandidates(point, pointIndex, sugar.argsOnly, false);
            List<LocalCandidate> matches = new ArrayList<>();
            for (LocalCandidate c : candidates) {
                if (!typeMatches(c.type, expected)) continue;
                if (!sugar.names.isEmpty() && !sugar.names.contains(c.name)) continue;
                if (sugar.index >= 0 && c.slot != sugar.index) continue;
                matches.add(c);
            }
            if (matches.isEmpty()) {
                if (sugar.index >= 0) {
                    // allow explicit slot index even if LVT is stripped
                    return sugar.index;
                }
                throw new MixtiException(op.context + ": @Local could not resolve a local of type "
                        + expected.getClassName() + (sugar.names.isEmpty() ? "" : " named " + sugar.names)
                        + " at injection point");
            }
            int ordinal = sugar.ordinal >= 0 ? sugar.ordinal : 0;
            if (ordinal >= matches.size()) {
                throw new MixtiException(op.context + ": @Local ordinal " + ordinal + " out of range");
            }
            return matches.get(ordinal).slot;
        }

        private boolean typeMatches(Type actual, Type expected) {
            return actual.equals(expected);
        }

        private List<LocalCandidate> collectLocalCandidates(AbstractInsnNode point, int pointIndex,
                                                             boolean argsOnly, boolean forModifyVariable) {
            List<LocalCandidate> list = new ArrayList<>();
            int idx = pointIndex < 0 ? 0 : pointIndex;
            if (!targetStatic && !argsOnly) {
                list.add(new LocalCandidate(0, targetType, "this", -1, Integer.MAX_VALUE));
            }
            Map<Integer, String> paramNames = new LinkedHashMap<>();
            if (method.parameters != null) {
                int p = 0;
                for (org.objectweb.asm.tree.ParameterNode pn : method.parameters) {
                    if (p < targetArgs.length && pn != null && pn.name != null) {
                        paramNames.put(p, pn.name);
                    }
                    p++;
                }
            }
            if (method.localVariables != null) {
                for (LocalVariableNode lv : method.localVariables) {
                    for (int i = 0; i < targetArgSlots.length; i++) {
                        if (lv.index == targetArgSlots[i] && !paramNames.containsKey(i)) {
                            paramNames.put(i, lv.name);
                        }
                    }
                }
            }
            for (int i = 0; i < targetArgs.length; i++) {
                String name = paramNames.getOrDefault(i, "arg" + i);
                list.add(new LocalCandidate(targetArgSlots[i], targetArgs[i], name, -1, Integer.MAX_VALUE));
            }
            if (!argsOnly && method.localVariables != null) {
                for (LocalVariableNode lv : method.localVariables) {
                    boolean isParamSlot = false;
                    for (int s : targetArgSlots) {
                        if (s == lv.index) {
                            isParamSlot = true;
                            break;
                        }
                    }
                    if (isParamSlot) continue;
                    int start = labelIndex.getOrDefault(lv.start, 0);
                    int end = labelIndex.getOrDefault(lv.end, Integer.MAX_VALUE);
                    if (idx < start || idx >= end) continue;
                    list.add(new LocalCandidate(lv.index, Type.getType(lv.desc), lv.name, start, end));
                }
            }
            return list;
        }
    }
}
