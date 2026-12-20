package io.mikaple.mixti.internal;

import io.mikaple.mixti.MixtiException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Applies all registered mixin plans to one target class file using ASM. */
public final class TargetTransformer implements Opcodes {
    public record SchemaMember(String name, String desc, int access) {
    }

    public record RetainedSchema(Set<String> interfaces, Map<String, SchemaMember> methods) {
        public static final RetainedSchema EMPTY = new RetainedSchema(
                Collections.emptySet(), Collections.emptyMap());

        public boolean isEmpty() {
            return interfaces.isEmpty() && methods.isEmpty();
        }
    }

    public record TransformResult(byte[] bytes, boolean schemaApplied, Set<String> schemaOwners,
                                  RetainedSchema retainedSchema) {
        public TransformResult(byte[] bytes, boolean schemaApplied) {
            this(bytes, schemaApplied, Collections.emptySet(), RetainedSchema.EMPTY);
        }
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
    private static final String LAMBDA_METAFACTORY = "java/lang/invoke/LambdaMetafactory";
    private static volatile boolean lenient;

    private TargetTransformer() {
    }

    /** Enables lenient handling for third-party mods loaded by launchers (skip unsupported injections). */
    public static void setLenient(boolean value) {
        lenient = value;
    }

    public static boolean isLenient() {
        return lenient;
    }

    private static void warnSkipped(String message) {
        System.err.println("[Mixti] " + message);
    }


    public static TransformResult transform(String targetInternalName, byte[] classBytes,
                                            List<MixinPlan> plans, ClassLoader loader,
                                            boolean retransforming, boolean schemaAllowed,
                                            RetainedSchema retainedSchema) {
        if (retainedSchema == null) retainedSchema = RetainedSchema.EMPTY;
        ClassNode target = new ClassNode();
        new ClassReader(classBytes).accept(target, 0);
        if ((plans == null || plans.isEmpty()) && retainedSchema.isEmpty()) {
            return new TransformResult(classBytes, false, Collections.emptySet(), retainedSchema);
        }
        Map<String, Integer> originalMethodAccess = new LinkedHashMap<>();
        for (MethodNode m : target.methods) {
            originalMethodAccess.put(MixinDefinition.methodKey(m), m.access);
        }
        Set<String> originalInterfaces = new LinkedHashSet<>(target.interfaces);
        List<MixinPlan> ordered = plans == null ? new ArrayList<>() : new ArrayList<>(plans);
        ordered.sort(Comparator.comparingInt(MixinPlan::priority)
                .thenComparingLong(MixinPlan::sequence));

        Type targetType = Type.getObjectType(targetInternalName);
        Type selfType = HelperGenerator.helperSelfType(targetInternalName, loader);
        SchemaOps schema = new SchemaOps();
        boolean hasWrapMethod = false;
        for (MixinPlan plan : ordered) {
            schema.addFromMixin(plan.definition(), plan, targetInternalName);
            for (MixinDefinition.InjectionSpec spec : plan.definition().injections) {
                if (spec.kind == MixinDefinition.Kind.WRAP_METHOD) {
                    hasWrapMethod = true;
                }
            }
        }
        boolean schemaNeeded = schema.wouldChange(target) || hasWrapMethod || !retainedSchema.isEmpty();
        if (schemaNeeded && retransforming && !schemaAllowed) {
            throw new MixtiException("Target " + targetInternalName.replace('/', '.')
                    + " is already loaded and this mixin requires schema changes "
                    + "(@Accessor/@Invoker/interface/WrapMethod). Register schema-changing mixins "
                    + "before the target class is loaded.");
        }
        schema.apply(target, targetType, selfType);
        applyConstructorInitializers(target, targetType, ordered, selfType);

        Map<MethodNode, List<ResolvedOp>> opsByMethod = new IdentityHashMap<>();
        List<MethodNode> orderedMethods = new ArrayList<>();
        for (MixinPlan plan : ordered) {
            collectPlan(target, targetType, plan, opsByMethod, orderedMethods, selfType);
        }

        if (opsByMethod.isEmpty() && !schemaNeeded) {
            return new TransformResult(classBytes, false, Collections.emptySet(), retainedSchema);
        }

        for (MethodNode method : orderedMethods) {
            List<ResolvedOp> ops = opsByMethod.get(method);
            if (ops == null || ops.isEmpty()) {
                continue;
            }
            new MethodPatcher(target, method, ops, targetType, loader).patch();
        }

        // Keep every schema member ever added to this loaded class: the JVM
        // forbids deleting methods/interfaces during retransformation and also
        // requires the interface array order to stay identical. Rebuild the
        // order as [original interfaces, previously retained interfaces, any
        // newly added schema interfaces].
        LinkedHashSet<String> orderedInterfaces = new LinkedHashSet<>(originalInterfaces);
        orderedInterfaces.addAll(retainedSchema.interfaces());
        orderedInterfaces.addAll(target.interfaces);
        target.interfaces.clear();
        target.interfaces.addAll(orderedInterfaces);
        for (Map.Entry<String, SchemaMember> entry : retainedSchema.methods().entrySet()) {
            SchemaMember member = entry.getValue();
            MethodNode existing = findMethod(target, member.name(), member.desc());
            if (existing == null) {
                MethodNode stub = new MethodNode(member.access(), member.name(), member.desc(), null, null);
                Type returnType = Type.getReturnType(member.desc());
                if (canDelegateToSuper(loader, target, member)) {
                    stub.instructions.add(new VarInsnNode(ALOAD, 0));
                    Type[] args = Type.getArgumentTypes(member.desc());
                    int slot = 1;
                    for (Type arg : args) {
                        AsmUtil.load(stub.instructions, arg, slot);
                        slot += arg.getSize();
                    }
                    stub.instructions.add(new MethodInsnNode(INVOKESPECIAL, target.superName,
                            member.name(), member.desc(), false));
                } else {
                    AsmUtil.pushDefault(stub.instructions, returnType);
                }
                stub.instructions.add(new InsnNode(AsmUtil.returnOpcode(returnType)));
                target.methods.add(stub);
            }
        }
        LinkedHashSet<String> updatedInterfaces = new LinkedHashSet<>();
        for (String iface : target.interfaces) {
            if (!originalInterfaces.contains(iface)) {
                updatedInterfaces.add(iface);
            }
        }
        Map<String, SchemaMember> updatedMethods = new LinkedHashMap<>(retainedSchema.methods());
        for (MethodNode m : target.methods) {
            String key = MixinDefinition.methodKey(m);
            if (originalMethodAccess.containsKey(key)) {
                continue;
            }
            SchemaMember previous = retainedSchema.methods().get(key);
            int access = previous != null ? previous.access() : m.access;
            m.access = access;
            updatedMethods.put(key, new SchemaMember(m.name, m.desc, access));
        }
        RetainedSchema updatedRetained = new RetainedSchema(updatedInterfaces, updatedMethods);
        ClassWriter cw = new AsmUtil.SafeClassWriter(loader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        target.accept(cw);
        byte[] outBytes = cw.toByteArray();
        return new TransformResult(outBytes, schemaNeeded,
                schemaNeeded ? schema.appliedSchemaOwners() : Collections.emptySet(), updatedRetained);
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
        ordered.sort(Comparator.comparingInt(MixinPlan::priority)
                .thenComparingLong(MixinPlan::sequence));
        Type targetType = Type.getObjectType(targetInternalName);
        Type selfType = HelperGenerator.helperSelfType(targetInternalName, loader);
        Map<MethodNode, List<ResolvedOp>> opsByMethod = new IdentityHashMap<>();
        List<MethodNode> orderedMethods = new ArrayList<>();
        for (MixinPlan plan : ordered) {
            collectPlan(target, targetType, plan, opsByMethod, orderedMethods, selfType);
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

    private static void applyConstructorInitializers(ClassNode target, Type targetType,
                                                     List<MixinPlan> plans, Type selfType) {
        if ((target.access & ACC_INTERFACE) != 0) return;
        for (MethodNode method : target.methods) {
            if (!method.name.equals("<init>") || method.instructions == null) continue;
            AbstractInsnNode superCall = null;
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode m && m.getOpcode() == INVOKESPECIAL
                        && m.name.equals("<init>")
                        && (m.owner.equals(target.superName) || m.owner.equals(target.name))) {
                    superCall = insn;
                    break;
                }
            }
            if (superCall == null) continue;
            AbstractInsnNode after = superCall.getNext();
            for (MixinPlan plan : plans) {
                if (!plan.definition().hasConstructorInit) continue;
                InsnList code = new InsnList();
                code.add(new VarInsnNode(ALOAD, 0));
                AsmUtil.invokeStatic(code, plan.helperInternalName(), "mixti$init",
                        Type.getMethodDescriptor(Type.VOID_TYPE, selfType));
                if (after != null) {
                    method.instructions.insertBefore(after, code);
                } else {
                    method.instructions.insert(superCall, code);
                }
            }
        }
    }

    private static void collectPlan(ClassNode target, Type targetType, MixinPlan plan,
                                    Map<MethodNode, List<ResolvedOp>> opsByMethod,
                                    List<MethodNode> orderedMethods, Type selfType) {
        MixinDefinition def = plan.definition();
        String context = "mixin " + def.mixinInternalName.replace('/', '.') + " -> target "
                + targetType.getClassName();

        for (MixinDefinition.InjectionSpec spec : def.injections) {
            try {
                List<MethodNode> targetMethods = resolveTargets(target, spec, context);
                if (targetMethods.isEmpty()) {
                    continue;
                }
                if (spec.methods != null && spec.methods.contains("*") && targetMethods.size() > 1) {
                    targetMethods.removeIf(m -> !methodHasMatchingPoint(m, spec, context));
                    if (targetMethods.isEmpty()) {
                        if (!spec.require) continue;
                        throw new MixtiException(context + ": wildcard selector matched no method containing the injection point");
                    }
                }
                if (spec.kind != MixinDefinition.Kind.OVERWRITE && !def.overwriteMethods.isEmpty()) {
                    targetMethods.removeIf(m -> def.overwriteMethods.contains(MixinDefinition.methodKey(m.name, m.desc)));
                    if (targetMethods.isEmpty()) {
                        // Injection targets the mixin's own @Overwrite body; it is applied during helper generation.
                        continue;
                    }
                }
                for (MethodNode targetMethod : targetMethods) {
                    ResolvedHandler handler;
                    try {
                        handler = resolveHandler(def, plan, spec, selfType, context);
                        validateOp(handler, spec, targetMethod, targetType, context);
                    } catch (MixtiException e) {
                        if (targetMethods.size() > 1) {
                            // Sponge Mixin silently skips a selector whose target signature is
                            // incompatible with the handler when multiple targets are selected.
                            continue;
                        }
                        throw e;
                    }
                    ResolvedOp op = new ResolvedOp(plan, spec, handler, context);
                    List<ResolvedOp> ops = opsByMethod.get(targetMethod);
                    if (ops == null) {
                        ops = new ArrayList<>();
                        opsByMethod.put(targetMethod, ops);
                        orderedMethods.add(targetMethod);
                    }
                    ops.add(op);
                }
            } catch (RuntimeException e) {
                if (!lenient) throw e;
                warnSkipped("Skipping injection in " + context + ": " + e.getMessage());
            }
        }
    }

    private static boolean methodHasMatchingPoint(MethodNode method, MixinDefinition.InjectionSpec spec,
                                                  String context) {
        if (method.instructions == null) return false;
        if (spec.ats.isEmpty()) return true;
        for (MixinDefinition.AtSpec at : spec.ats) {
            switch (at.value) {
                case "INVOKE", "INVOKE_ASSIGN" -> {
                    InvokePattern pattern = parseInvokePattern(at, context);
                    for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                        if (insn instanceof MethodInsnNode m && pattern.matches(m)) return true;
                    }
                }
                case "FIELD" -> {
                    FieldTarget ft = parseFieldTarget(at.target, context);
                    for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                        if (insn instanceof FieldInsnNode f && f.owner.equals(ft.owner)
                                && f.name.equals(ft.name) && f.desc.equals(ft.desc)
                                && (at.opcode < 0 || f.getOpcode() == at.opcode)) return true;
                    }
                }
                case "NEW" -> {
                    NewTarget nt = parseNewTarget(at.target, context);
                    for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                        if (insn instanceof TypeInsnNode t && t.getOpcode() == NEW && t.desc.equals(nt.owner)) return true;
                    }
                }
                default -> {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean globMatch(String pattern, String value) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') regex.append(".*");
            else if (c == '?') regex.append('.');
            else regex.append(Pattern.quote(String.valueOf(c)));
        }
        return value.matches(regex.toString());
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
            String trimmed = selector.trim();
            java.util.regex.Pattern regexName = null;
            java.util.regex.Pattern regexDesc = null;
            if (trimmed.startsWith("/")) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("^/(.*?)/\\s+desc=/(.*)/$").matcher(trimmed);
                if (m.matches()) {
                    regexName = java.util.regex.Pattern.compile(m.group(1));
                    regexDesc = java.util.regex.Pattern.compile(m.group(2));
                } else {
                    java.util.regex.Matcher nameOnly = java.util.regex.Pattern
                            .compile("^/(.*)/$").matcher(trimmed);
                    if (nameOnly.matches()) {
                        regexName = java.util.regex.Pattern.compile(nameOnly.group(1));
                    }
                }
            }
            int open = regexName == null ? selector.indexOf('(') : -1;
            String name = open < 0 ? selector.trim() : selector.substring(0, open).trim();
            String desc = open < 0 ? null : selector.substring(open).trim();
            List<MethodNode> matches = new ArrayList<>();
            boolean wildcard = regexName != null || name.indexOf('*') >= 0 || name.indexOf('?') >= 0;
            for (MethodNode m : target.methods) {
                if (regexName != null) {
                    if (!regexName.matcher(m.name).find()) continue;
                    if (regexDesc != null && !regexDesc.matcher(m.desc).find()) continue;
                    if (regexDesc == null && (m.access & ACC_BRIDGE) != 0) continue;
                    matches.add(m);
                    continue;
                }
                if (wildcard) {
                    if (!globMatch(name, m.name)) continue;
                } else if (!m.name.equals(name)) {
                    continue;
                }
                if (desc != null && !m.desc.equals(desc)) continue;
                if (desc == null && (m.access & ACC_BRIDGE) != 0) continue;
                matches.add(m);
            }
            if (matches.isEmpty()) {
                continue;
            }
            if (desc == null && matches.size() > 1 && !wildcard) {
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
                if (filtered.size() > 1) {
                    // Prefer candidates whose static-ness matches the handler, mirroring
                    // Sponge Mixin's target selection for overloaded method names.
                    boolean handlerStatic = spec.handler != null && spec.handler.isStatic;
                    List<MethodNode> staticMatched = new ArrayList<>();
                    for (MethodNode m : filtered) {
                        if (((m.access & ACC_STATIC) != 0) == handlerStatic) {
                            staticMatched.add(m);
                        }
                    }
                    if (!staticMatched.isEmpty()) {
                        filtered = staticMatched;
                    }
                }
                if (filtered.size() == 1) {
                    matches = filtered;
                } else if (filtered.isEmpty()) {
                    matches = List.of();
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
        if (result.isEmpty()) {
            if (!spec.require) {
                return result;
            }
            throw new MixtiException(context + ": target method not found: " + selectors);
        }
        return result;
    }

    private static ResolvedHandler resolveHandler(MixinDefinition def, MixinPlan plan,
                                                  MixinDefinition.InjectionSpec spec, Type selfType,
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
                p.localTargetType = localTargetType(type, info.genericParamTypes.get(i));
            } else if (share != null) {
                p.kind = ParamKind.SHARE;
                p.share = share;
            } else if (callbackKind(type) != null && info.cancellableParams.containsKey(i)) {
                p.kind = ParamKind.CANCELLABLE;
                p.callbackKind = callbackKind(type);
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
        String mappedDesc = AsmUtil.remapCallbacks(info.desc);
        String helperDesc = handlerInstance ? AsmUtil.prependArgument(mappedDesc, selfType) : mappedDesc;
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
                validatePrefix(handler, targetArgs, "@Inject", context, spec.localCapture);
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
                    validateInjectAt(handler, at, context);
                }
            }
            case REDIRECT -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @Redirect handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0) {
                    throw new MixtiException(context + ": invalid @Redirect handler parameters");
                }
                requireRedirectAt(spec, context);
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
                requireExpressionValueAt(handler, spec, "@WrapOperation", context);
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
                if (spec.ats.isEmpty()) {
                    throw new MixtiException(context + ": @WrapWithCondition requires @At");
                }
                for (MixinDefinition.AtSpec at : spec.ats) {
                    if ("INVOKE".equals(at.value)) {
                        parseInvokePattern(at, context);
                    } else if ("FIELD".equals(at.value)) {
                        parseFieldTarget(at.target, context);
                    } else {
                        throw new MixtiException(context + ": @WrapWithCondition only supports @At(\"INVOKE\") or @At(\"FIELD\")");
                    }
                }
            }
            case MODIFY_EXPRESSION_VALUE -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @ModifyExpressionValue handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount < 1) {
                    throw new MixtiException(context + ": @ModifyExpressionValue handler needs a value parameter");
                }
                requireExpressionValueAt(handler, spec, "@ModifyExpressionValue", context);
            }
            case MODIFY_RETURN_VALUE -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @ModifyReturnValue handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount < 1) {
                    throw new MixtiException(context + ": @ModifyReturnValue handler needs a value parameter");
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
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount < 1) {
                    throw new MixtiException(context + ": @ModifyReceiver handler needs a receiver parameter");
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
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount < 1) {
                    throw new MixtiException(context + ": @ModifyVariable handler needs a value parameter");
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
                    validateInjectAt(handler, at, context);
                }
            }
            case MODIFY_ARG -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @ModifyArg handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount < 1) {
                    throw new MixtiException(context + ": @ModifyArg handler needs at least one argument parameter");
                }
                requireInvokeAt(spec, "@ModifyArg", context);
            }
            case MODIFY_ARGS -> {
                if (instanceNeedsTarget) {
                    throw new MixtiException(context + ": instance @ModifyArgs handler cannot target static method");
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0 || handler.normalCount < 1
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
                if (spec.constants.isEmpty()) {
                    throw new MixtiException(context + ": @ModifyConstant needs at least one @Constant");
                }
                boolean classConstant = false;
                for (MixinDefinition.ConstantSpec cs : spec.constants) {
                    if (cs.hasClass) classConstant = true;
                }
                if (handler.callbackCount > 0 || handler.operationCount > 0) {
                    throw new MixtiException(context + ": invalid @ModifyConstant handler parameters");
                }
                if (handler.normalCount == 2 && classConstant
                        && handler.returnType.equals(BOOLEAN_TYPE)
                        && secondNormalType(handler).equals(CLASS_TYPE)) {
                    // Sponge Mixin supports @ModifyConstant(classValue=...) on INSTANCEOF with
                    // handler (Object, Class) -> boolean.
                } else {
                    if (handler.normalCount != 1) {
                        throw new MixtiException(context + ": @ModifyConstant handler needs one constant parameter");
                    }
                    if (!handler.returnType.equals(firstNormalType(handler))) {
                        throw new MixtiException(context + ": @ModifyConstant return type must match its parameter");
                    }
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

    private static void validateInjectAt(ResolvedHandler handler, MixinDefinition.AtSpec at, String context) {
        switch (at.value) {
            case "HEAD", "RETURN", "TAIL", "LOAD", "STORE" -> {
            }
            case "INVOKE", "INVOKE_ASSIGN" -> parseInvokePattern(at, context);
            case "NEW" -> parseNewTarget(at.target, context);
            case "FIELD" -> parseFieldTarget(at.target, context);
            case "CONSTANT" -> {
                if ((at.target == null || at.target.isEmpty()) && at.constant == null) {
                    throw new MixtiException(context + ": @At(\"CONSTANT\") requires a target or args");
                }
            }
            case "MIXINEXTRAS:EXPRESSION", "MIXINEXTRAS:EXPRESSION:LAST" -> {
                if (handler == null || handler.info.expressions.isEmpty()) {
                    throw new MixtiException(context + ": @At(\"MIXINEXTRAS:EXPRESSION\") requires an @Expression handler");
                }
            }
            default -> throw new MixtiException(context + ": unsupported @At " + at.value);
        }
    }

    private static void requireRedirectAt(MixinDefinition.InjectionSpec spec, String context) {
        if (spec.ats.isEmpty()) {
            throw new MixtiException(context + ": @Redirect requires @At");
        }
        for (MixinDefinition.AtSpec at : spec.ats) {
            if ("INVOKE".equals(at.value)) {
                parseInvokePattern(at, context);
            } else if ("NEW".equals(at.value)) {
                parseNewTarget(at.target, context);
            } else if ("FIELD".equals(at.value)) {
                parseFieldTarget(at.target, context);
            } else {
                throw new MixtiException(context + ": @Redirect supports @At(\"INVOKE\"), @At(\"NEW\") or @At(\"FIELD\")");
            }
        }
    }

    private static void requireExpressionValueAt(ResolvedHandler handler, MixinDefinition.InjectionSpec spec,
                                                 String name, String context) {
        if (spec.ats.isEmpty()) {
            throw new MixtiException(context + ": " + name + " requires @At");
        }
        for (MixinDefinition.AtSpec at : spec.ats) {
            switch (at.value) {
                case "INVOKE" -> parseInvokePattern(at, context);
                case "NEW" -> parseNewTarget(at.target, context);
                case "FIELD" -> parseFieldTarget(at.target, context);
                case "CONSTANT" -> {
                    if ((at.target == null || at.target.isEmpty()) && at.constant == null) {
                        throw new MixtiException(context + ": @At(\"CONSTANT\") requires a target or args");
                    }
                }
                case "MIXINEXTRAS:EXPRESSION", "MIXINEXTRAS:EXPRESSION:LAST" -> {
                    if (handler.info.expressions.isEmpty()) {
                        throw new MixtiException(context + ": @At(\"MIXINEXTRAS:EXPRESSION\") requires an @Expression handler");
                    }
                }
                default -> throw new MixtiException(context + ": " + name + " does not support @At(\"" + at.value + "\")");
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

    private static Type secondNormalType(ResolvedHandler handler) {
        int seen = 0;
        for (ParamSpec p : handler.params) {
            if (p.kind != ParamKind.NORMAL) continue;
            if (seen++ == 1) return p.type;
        }
        throw new MixtiException("Missing second normal handler parameter");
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

    private static void validatePrefix(ResolvedHandler handler, Type[] targetArgs, String name, String context,
                                       boolean allowExtra) {
        int i = 0;
        for (ParamSpec p : handler.params) {
            if (p.kind != ParamKind.NORMAL) continue;
            if (i >= targetArgs.length) {
                if (allowExtra) {
                    i++;
                    continue;
                }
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

    private static Type localTargetType(Type paramType, Type genericType) {
        if (paramType.getSort() != Type.OBJECT) return paramType;
        return switch (paramType.getInternalName()) {
            case "com/llamalad7/mixinextras/sugar/ref/LocalRef" -> genericType != null ? genericType : OBJECT_TYPE;
            case "com/llamalad7/mixinextras/sugar/ref/LocalBooleanRef" -> BOOLEAN_TYPE;
            case "com/llamalad7/mixinextras/sugar/ref/LocalByteRef" -> Type.BYTE_TYPE;
            case "com/llamalad7/mixinextras/sugar/ref/LocalCharRef" -> Type.CHAR_TYPE;
            case "com/llamalad7/mixinextras/sugar/ref/LocalShortRef" -> Type.SHORT_TYPE;
            case "com/llamalad7/mixinextras/sugar/ref/LocalIntRef" -> Type.INT_TYPE;
            case "com/llamalad7/mixinextras/sugar/ref/LocalLongRef" -> Type.LONG_TYPE;
            case "com/llamalad7/mixinextras/sugar/ref/LocalFloatRef" -> Type.FLOAT_TYPE;
            case "com/llamalad7/mixinextras/sugar/ref/LocalDoubleRef" -> Type.DOUBLE_TYPE;
            default -> paramType;
        };
    }

    private static boolean isSugarRefType(Type type) {
        return type.getSort() == Type.OBJECT
                && type.getInternalName().startsWith("com/llamalad7/mixinextras/sugar/ref/Local");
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

    private record NewTarget(String owner, String desc) {
    }

    private static NewTarget parseNewTarget(String target, String context) {
        if (target == null || target.isEmpty()) {
            throw new MixtiException(context + ": @At(\"NEW\") requires a target");
        }
        String t = target.trim();
        if (t.startsWith("(")) {
            int close = t.indexOf(')');
            if (close < 0) throw new MixtiException(context + ": invalid NEW target: " + target);
            String ret = t.substring(close + 1);
            if (!ret.startsWith("L") || !ret.endsWith(";")) {
                throw new MixtiException(context + ": invalid NEW target return type: " + target);
            }
            String owner = ret.substring(1, ret.length() - 1);
            String desc = t.substring(0, close + 1) + "V";
            return new NewTarget(owner, desc);
        }
        if (t.startsWith("L") && t.endsWith(";") && t.indexOf(';') == t.length() - 1) {
            return new NewTarget(t.substring(1, t.length() - 1), null);
        }
        if (t.startsWith("L")) {
            throw new MixtiException(context + ": invalid NEW target: " + target);
        }
        return new NewTarget(t.replace('.', '/'), null);
    }

    private record FieldTarget(String owner, String name, String desc) {
    }

    private static FieldTarget parseFieldTarget(String target, String context) {
        if (target == null || target.isEmpty()) {
            throw new MixtiException(context + ": @At(\"FIELD\") requires a target");
        }
        String t = target.trim();
        int semi = t.indexOf(';');
        if (!t.startsWith("L") || semi < 0) {
            throw new MixtiException(context + ": invalid FIELD target: " + target);
        }
        String owner = t.substring(1, semi);
        String rest = t.substring(semi + 1);
        int colon = rest.indexOf(':');
        if (colon < 0) {
            throw new MixtiException(context + ": invalid FIELD target: " + target);
        }
        return new FieldTarget(owner, rest.substring(0, colon), rest.substring(colon + 1));
    }

    private static InvokePattern parseInvokePattern(MixinDefinition.AtSpec at, String context) {
        String target = at.target;
        if (target == null || target.isEmpty()) {
            throw new MixtiException(context + ": @At(\"INVOKE\") requires a target");
        }
        return parseMethodSelector(target, context);
    }

    private static InvokePattern parseMethodSelector(String target, String context) {
        if (target.startsWith("L")) {
            int semi = target.indexOf(';');
            if (semi < 0) {
                throw new MixtiException(context + ": invalid method target: " + target);
            }
            int open = target.indexOf('(', semi);
            if (open < 0) {
                throw new MixtiException(context + ": invalid method target: " + target);
            }
            String owner = target.substring(1, semi);
            String name = target.substring(semi + 1, open);
            String desc = target.substring(open);
            return new InvokePattern(owner, name, desc);
        }
        int open = target.indexOf('(');
        if (open < 0) {
            throw new MixtiException(context + ": invalid method target: " + target);
        }
        int dot = target.lastIndexOf('.', open);
        if (dot <= 0) {
            throw new MixtiException(context + ": invalid method target: " + target);
        }
        String owner = target.substring(0, dot).replace('.', '/');
        String name = target.substring(dot + 1, open);
        String desc = target.substring(open);
        return new InvokePattern(owner, name, desc);
    }

    // ------------------------------------------------------------------
    // Model
    // ------------------------------------------------------------------

    private enum ParamKind {
        NORMAL, CALLBACK, CANCELLABLE, OPERATION, LOCAL, SHARE
    }

    private enum CallbackKind {
        OUR_VOID, OUR_RET, SPONGE_VOID, SPONGE_RET
    }

    private static final class ParamSpec {
        ParamKind kind;
        Type type;
        int normalIndex;
        MixinDefinition.LocalSugar local;
        Type localTargetType;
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
        final int cancellableCount;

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
            int cancellable = 0;
            for (ParamSpec p : params) if (p.kind == ParamKind.CANCELLABLE) cancellable++;
            this.cancellableCount = cancellable;
        }

        CallbackKind callbackKind() {
            for (ParamSpec p : params) {
                if (p.kind == ParamKind.CALLBACK || p.kind == ParamKind.CANCELLABLE) {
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
        final Map<String, String> interfaceOwners = new LinkedHashMap<>();
        final List<AccessorContribution> accessors = new ArrayList<>();
        final List<MethodContribution> mergedMethods = new ArrayList<>();
        final Set<String> appliedSchemaOwners = new LinkedHashSet<>();

        public Set<String> appliedSchemaOwners() {
            return Collections.unmodifiableSet(appliedSchemaOwners);
        }

        public void addFromMixin(MixinDefinition def, MixinPlan plan, String targetInternalName) {
            if (def.isInterface) {
                boolean extendsTarget = def.classNode.interfaces != null
                        && def.classNode.interfaces.contains(targetInternalName);
                if (extendsTarget) {
                    for (String iface : def.classNode.interfaces) {
                        if (!iface.equals(targetInternalName)) {
                            interfaces.add(iface);
                            interfaceOwners.putIfAbsent(iface, plan.owner());
                        }
                    }
                } else {
                    interfaces.add(def.mixinInternalName);
                    interfaceOwners.putIfAbsent(def.mixinInternalName, plan.owner());
                }
            } else {
                for (String iface : def.classNode.interfaces) {
                    if (!iface.equals(targetInternalName)) {
                        interfaces.add(iface);
                        interfaceOwners.putIfAbsent(iface, plan.owner());
                    }
                }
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

        public void apply(ClassNode target, Type targetType, Type selfType) {
            applyInternal(target, targetType, target, selfType);
        }

        /** Applies only the merged interfaces/methods to a standalone shadow subclass. */
        public void applyToShadow(ClassNode shadow, Type targetType, ClassNode baseTarget, Type selfType) {
            applyInternal(shadow, targetType, baseTarget, selfType);
        }

        private void applyInternal(ClassNode target, Type targetType, ClassNode baseTarget, Type selfType) {
            appliedSchemaOwners.clear();
            for (String iface : interfaces) {
                if (!target.interfaces.contains(iface)) {
                    target.interfaces.add(iface);
                    String owner = interfaceOwners.get(iface);
                    if (owner != null) appliedSchemaOwners.add(owner);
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
                        : AsmUtil.prependArgument(a.spec.methodDesc, selfType);
                AsmUtil.invokeStatic(insns, a.plan.helperInternalName(), a.spec.methodName, helperDesc);
                insns.add(new InsnNode(AsmUtil.returnOpcode(returnType)));
                target.methods.add(m);
                appliedSchemaOwners.add(a.plan.owner());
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
                        : AsmUtil.prependArgument(src.desc, selfType);
                AsmUtil.invokeStatic(insns, contribution.plan.helperInternalName(), src.name, helperDesc);
                insns.add(new InsnNode(AsmUtil.returnOpcode(returnType)));
                target.methods.add(m);
                appliedSchemaOwners.add(contribution.plan.owner());
            }
        }
    }

    private record MethodContribution(MixinDefinition def, MixinPlan plan, MethodNode method) {
    }

    private record AccessorContribution(MixinDefinition def, MixinPlan plan,
                                        MixinDefinition.AccessorSpec spec) {
    }

    /**
     * A mixin method merged into a target class overrides any inherited method
     * with the same signature. The JVM cannot delete that merged method when the
     * owning mod is unloaded, so the retained stub must forward to the superclass
     * implementation instead of replacing it with a default return value.
     */
    private static boolean canDelegateToSuper(ClassLoader loader, ClassNode target, SchemaMember member) {
        if ((member.access() & ACC_STATIC) != 0 || (member.access() & ACC_ABSTRACT) != 0) {
            return false;
        }
        if ((target.access & ACC_INTERFACE) != 0 || target.superName == null) {
            return false;
        }
        String targetPackage = packageName(target.name);
        String current = target.superName;
        for (int depth = 0; current != null && depth < 128; depth++) {
            ClassNode superNode = readClassMetadata(loader, current);
            if (superNode == null) {
                return false;
            }
            for (MethodNode method : superNode.methods) {
                if (!method.name.equals(member.name()) || !method.desc.equals(member.desc())) {
                    continue;
                }
                if ((method.access & (ACC_STATIC | ACC_ABSTRACT)) != 0) {
                    return false;
                }
                if ((method.access & (ACC_PUBLIC | ACC_PROTECTED)) != 0) {
                    return true;
                }
                if ((method.access & ACC_PRIVATE) != 0) {
                    return false;
                }
                return targetPackage.equals(packageName(current));
            }
            current = superNode.superName;
        }
        return false;
    }

    /** Reads superclass metadata from class resources without causing class loading during transformation. */
    private static ClassNode readClassMetadata(ClassLoader loader, String internalName) {
        String resource = internalName + ".class";
        try (java.io.InputStream in = loader == null
                ? ClassLoader.getSystemResourceAsStream(resource)
                : loader.getResourceAsStream(resource)) {
            if (in == null) {
                return null;
            }
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node,
                    ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return node;
        } catch (java.io.IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static String packageName(String binaryOrInternalName) {
        String name = binaryOrInternalName.replace('/', '.');
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(0, dot);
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
        Frame<BasicValue>[] frames;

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
            analyzeFrames();
            registerShares();
        }

        @SuppressWarnings("unchecked")
        private void analyzeFrames() {
            try {
                Analyzer<BasicValue> analyzer = new Analyzer<>(new LocalTypeInterpreter());
                this.frames = analyzer.analyze(target.name, method);
            } catch (Throwable t) {
                this.frames = null;
            }
        }

        private Type frameLocalType(int slot, int index) {
            if (frames == null || frames.length == 0) return null;
            int idx = Math.max(0, Math.min(index, frames.length - 1));
            Frame<BasicValue> frame = frames[idx];
            if (frame == null || slot >= frame.getLocals()) return null;
            BasicValue value = frame.getLocal(slot);
            if (value == null || value == BasicValue.UNINITIALIZED_VALUE) return null;
            Type type = value.getType();
            if (type == null || type.getSort() == Type.VOID) return null;
            return type;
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
            patchModifyVariables();
            patchInjectHeadAndVariables();
            patchReturns();
            patchConstants();
            patchNonInvokeModifyExpressions();
            patchSimpleInject();
            patchNewRedirects();
            patchInvocations();
        }

        private void patchSimpleInject() {
            for (ResolvedOp op : ops) {
                if (op.spec.kind != MixinDefinition.Kind.INJECT) continue;
                for (MixinDefinition.AtSpec at : op.spec.ats) {
                    if (!at.value.equals("NEW") && !at.value.equals("FIELD") && !at.value.equals("CONSTANT")
                            && !at.value.startsWith("MIXINEXTRAS:EXPRESSION")) continue;
                    try {
                        List<AbstractInsnNode> matches = new ArrayList<>();
                        if (at.value.startsWith("MIXINEXTRAS:EXPRESSION")) {
                            for (ExpressionPoint ep : findExpressionPoints(op, at)) {
                                matches.add(ep.node);
                            }
                        } else {
                            int count = 0;
                            SliceRange range = sliceRange(at, op.context);
                            for (AbstractInsnNode node : original) {
                                if (!matchesSimplePoint(node, at) || !inSlice(range, node)) continue;
                                int cur = count++;
                                if (at.ordinal >= 0 && cur != at.ordinal) continue;
                                matches.add(node);
                            }
                        }
                        if (matches.isEmpty()) {
                            if (!op.spec.require) continue;
                            throw new MixtiException(op.context + ": @At(\"" + at.value + "\") point did not match: " + at.target);
                        }
                        boolean after = "AFTER".equals(at.shift);
                        for (AbstractInsnNode node : matches) {
                            if (!method.instructions.contains(node)) continue;
                            InsnList code = new InsnList();
                            int callbackSlot = -1;
                            if (op.handler.callbackCount == 1) {
                                callbackSlot = alloc(Type.getType(Object.class));
                                emitCreateCallback(code, op.handler.callbackKind(), op.spec.cancellable,
                                        targetReturn, false, -1, true);
                                code.add(new VarInsnNode(ASTORE, callbackSlot));
                            }
                            emitHandlerCall(code, op, injectNormalSources(op, node), callbackSlot, null, null, node, indexOf(node), null);
                            if (after) method.instructions.insert(node, code);
                            else method.instructions.insertBefore(node, code);
                        }
                    } catch (RuntimeException e) {
                        if (!lenient) throw e;
                        warnSkipped("Skipping injection point in " + op.context + ": " + e.getMessage());
                    }
                }
            }
        }

        private boolean matchesSimplePoint(AbstractInsnNode node, MixinDefinition.AtSpec at) {
            if (at.value.equals("FIELD")) {
                if (!(node instanceof FieldInsnNode)) return false;
                FieldInsnNode f = (FieldInsnNode) node;
                String target = at.target;
                int semi = target.indexOf(';');
                if (semi < 0 || !target.startsWith("L")) return false;
                String owner = target.substring(1, semi);
                String rest = target.substring(semi + 1);
                int colon = rest.indexOf(':');
                if (colon < 0) return false;
                if (at.opcode >= 0 && f.getOpcode() != at.opcode) return false;
                return f.owner.equals(owner) && f.name.equals(rest.substring(0, colon))
                        && f.desc.equals(rest.substring(colon + 1));
            }
            if (at.value.equals("NEW")) {
                if (!(node instanceof TypeInsnNode) || node.getOpcode() != NEW) return false;
                TypeInsnNode t = (TypeInsnNode) node;
                NewTarget nt = parseNewTarget(at.target, "NEW");
                return newMatchesTarget(t, nt);
            }
            if (at.value.equals("CONSTANT")) {
                ConstantInfo ci = constantInfo(node);
                if (ci == null) return false;
                if (at.constant != null) {
                    return constantMatches(at.constant, ci);
                }
                return at.target.equals(String.valueOf(ci.value));
            }
            return false;
        }

        private enum ExpressionKind { VALUE, COMPARISON, ASSIGN, ASSIGN_FIELD }

        private static final class ExpressionPoint {
            final AbstractInsnNode node;
            final Type valueType;
            final ExpressionKind kind;
            final String expression;
            final String compareOp;
            final boolean takenWhenTrue;
            final JumpInsnNode jump;

            ExpressionPoint(AbstractInsnNode node, Type valueType, ExpressionKind kind, String expression,
                            String compareOp, boolean takenWhenTrue, JumpInsnNode jump) {
                this.node = node;
                this.valueType = valueType;
                this.kind = kind;
                this.expression = expression;
                this.compareOp = compareOp;
                this.takenWhenTrue = takenWhenTrue;
                this.jump = jump;
            }
        }

        private record NewMatch(TypeInsnNode newNode, MethodInsnNode initNode, boolean hadDup) {
        }

        private List<NewMatch> findNewMatches(NewTarget target, int ordinal, String context) {
            List<NewMatch> result = new ArrayList<>();
            int count = 0;
            for (int i = 0; i < original.size(); i++) {
                AbstractInsnNode raw = original.get(i);
                if (!(raw instanceof TypeInsnNode node) || node.getOpcode() != NEW) continue;
                if (!node.desc.equals(target.owner)) continue;
                int pending = 0;
                MethodInsnNode init = null;
                for (int j = i; j < original.size(); j++) {
                    AbstractInsnNode n = original.get(j);
                    if (n instanceof TypeInsnNode t && t.getOpcode() == NEW) {
                        pending++;
                    } else if (n instanceof MethodInsnNode m && m.getOpcode() == INVOKESPECIAL
                            && m.name.equals("<init>")) {
                        pending--;
                        if (pending <= 0) {
                            init = m;
                            break;
                        }
                    }
                }
                if (init == null || !init.owner.equals(target.owner)) continue;
                if (target.desc != null && !init.desc.equals(target.desc)) continue;
                int cur = count++;
                if (ordinal >= 0 && cur != ordinal) continue;
                AbstractInsnNode afterNew = nextReal(node);
                boolean hadDup = afterNew != null && afterNew.getOpcode() == DUP;
                result.add(new NewMatch(node, init, hadDup));
            }
            if (result.isEmpty()) {
                throw new MixtiException(context + ": @At(\"NEW\") did not match " + target.owner
                        + (target.desc == null ? "" : target.desc));
            }
            return result;
        }

        private boolean newMatchesTarget(TypeInsnNode node, NewTarget target) {
            if (!node.desc.equals(target.owner)) return false;
            if (target.desc == null) return true;
            int pending = 0;
            for (AbstractInsnNode n = node; n != null; n = n.getNext()) {
                if (n instanceof TypeInsnNode t && t.getOpcode() == NEW) {
                    pending++;
                } else if (n instanceof MethodInsnNode m && m.getOpcode() == INVOKESPECIAL
                        && m.name.equals("<init>")) {
                    pending--;
                    if (pending <= 0) {
                        return m.owner.equals(target.owner) && m.desc.equals(target.desc);
                    }
                }
            }
            return false;
        }

        private AbstractInsnNode nextReal(AbstractInsnNode node) {
            AbstractInsnNode n = node == null ? null : node.getNext();
            while (n != null && isPseudo(n)) n = n.getNext();
            return n;
        }

        private AbstractInsnNode previousReal(AbstractInsnNode node) {
            AbstractInsnNode n = node == null ? null : node.getPrevious();
            while (n != null && isPseudo(n)) n = n.getPrevious();
            return n;
        }

        private boolean isPseudo(AbstractInsnNode n) {
            return n instanceof LabelNode || n instanceof LineNumberNode
                    || n instanceof org.objectweb.asm.tree.FrameNode;
        }

        private List<ExpressionPoint> findExpressionPoints(ResolvedOp op, MixinDefinition.AtSpec at) {
            MixinDefinition def = op.plan.definition();
            ResolvedHandler handler = op.handler;
            if (handler.info.expressions.isEmpty()) {
                throw new MixtiException(op.context + ": missing @Expression annotation");
            }
            String expr = handler.info.expressions.get(0).trim();
            List<ExpressionPoint> result = new ArrayList<>();

            Matcher fieldAssign = Pattern.compile("^this\\.(\\w+)\\s*=\\s*@\\(\\?\\)$").matcher(expr);
            if (fieldAssign.matches()) {
                String fieldId = fieldAssign.group(1);
                MixinDefinition.ExpressionDefinition fieldDef = def.expressionDefinitions.get(fieldId);
                if (fieldDef != null && !fieldDef.fields.isEmpty()) {
                    FieldTarget ft = parseFieldTarget(fieldDef.fields.get(0), op.context);
                    for (AbstractInsnNode raw : original) {
                        if (raw instanceof FieldInsnNode f && f.getOpcode() == PUTFIELD
                                && f.owner.equals(ft.owner) && f.name.equals(ft.name)
                                && f.desc.equals(ft.desc)) {
                            result.add(new ExpressionPoint(f, Type.getType(f.desc),
                                    ExpressionKind.ASSIGN_FIELD, expr, null, false, null));
                        }
                    }
                    result = filterExpressionSlice(op, at, result);
                    if (result.isEmpty()) {
                        if (op.spec.require) {
                            throw new MixtiException(op.context + ": expression did not match: " + expr);
                        }
                        return result;
                    }
                    return result;
                }
            }

            Matcher assign = Pattern.compile("^(\\w+)\\s*=\\s*new\\s+([\\w.$]+)\\s*\\(\\s*\\)$").matcher(expr);
            if (assign.matches()) {
                String rhsId = assign.group(2);
                MixinDefinition.ExpressionDefinition rhsDef = def.expressionDefinitions.get(rhsId);
                String owner;
                if (rhsDef != null && !rhsDef.types.isEmpty()) {
                    owner = rhsDef.types.get(0).getInternalName();
                } else {
                    owner = rhsId.replace('.', '/');
                }
                for (NewMatch match : findNewMatches(new NewTarget(owner, null), -1, op.context)) {
                    AbstractInsnNode store = nextReal(match.initNode);
                    while (store instanceof TypeInsnNode t && t.getOpcode() == CHECKCAST) {
                        store = nextReal(store);
                    }
                    if (store instanceof VarInsnNode v && v.getOpcode() == ASTORE) {
                        result.add(new ExpressionPoint(store, Type.getObjectType(owner),
                                ExpressionKind.ASSIGN, expr, null, false, null));
                    }
                }
                result = filterExpressionSlice(op, at, result);
                if (result.isEmpty()) {
                    throw new MixtiException(op.context + ": expression did not match: " + expr);
                }
                return result;
            }

            if (expr.startsWith("this::")) {
                String id = expr.substring("this::".length()).trim();
                MixinDefinition.ExpressionDefinition methodDef = def.expressionDefinitions.get(id);
                if (methodDef == null || methodDef.methods.isEmpty()) {
                    throw new MixtiException(op.context + ": expression definition not found: " + id);
                }
                InvokePattern pattern = parseMethodSelector(methodDef.methods.get(0), op.context);
                for (AbstractInsnNode raw : original) {
                    if (raw instanceof InvokeDynamicInsnNode indy) {
                        if (!lambdaMatches(indy, pattern)) continue;
                        AbstractInsnNode prev = previousReal(indy);
                        if (prev instanceof VarInsnNode v && v.getOpcode() == ALOAD && v.var != 0) continue;
                        Type rt = Type.getReturnType(indy.desc);
                        result.add(new ExpressionPoint(indy, rt, ExpressionKind.VALUE, expr, null, false, null));
                    } else if (raw instanceof MethodInsnNode m
                            && m.owner.equals(pattern.owner) && m.name.equals(pattern.name)
                            && m.desc.equals(pattern.desc)) {
                        result.add(new ExpressionPoint(m, Type.getReturnType(m.desc),
                                ExpressionKind.VALUE, expr, null, false, null));
                    }
                }
                result = filterExpressionSlice(op, at, result);
                if (result.isEmpty()) {
                    throw new MixtiException(op.context + ": expression did not match: " + expr);
                }
                return result;
            }

            Matcher cmp = Pattern.compile("^(\\w+)\\s*(==|!=)\\s*null$").matcher(expr);
            String varId = null;
            String cmpOp = null;
            if (cmp.matches()) {
                varId = cmp.group(1);
                cmpOp = cmp.group(2);
            } else {
                cmp = Pattern.compile("^null\\s*(==|!=)\\s*(\\w+)$").matcher(expr);
                if (cmp.matches()) {
                    cmpOp = cmp.group(1);
                    varId = cmp.group(2);
                }
            }
            if (varId != null) {
                MixinDefinition.ExpressionDefinition localDef = def.expressionDefinitions.get(varId);
                for (AbstractInsnNode raw : original) {
                    if (!(raw instanceof JumpInsnNode jump)) continue;
                    if (jump.getOpcode() != IFNULL && jump.getOpcode() != IFNONNULL) continue;
                    int idx = indexOf(jump);
                    java.util.Set<Integer> slots = localDef == null ? java.util.Set.of()
                            : definitionLocalSlots(localDef, jump, idx);
                    if (slots.isEmpty()) continue;
                    AbstractInsnNode prev = previousReal(jump);
                    if (!(prev instanceof VarInsnNode v) || v.getOpcode() != ALOAD || !slots.contains(v.var)) {
                        continue;
                    }
                    boolean takenWhenTrue;
                    if ("!=".equals(cmpOp)) {
                        takenWhenTrue = jump.getOpcode() == IFNONNULL;
                    } else {
                        takenWhenTrue = jump.getOpcode() == IFNULL;
                    }
                    result.add(new ExpressionPoint(jump, BOOLEAN_TYPE, ExpressionKind.COMPARISON,
                            expr, cmpOp, takenWhenTrue, jump));
                }
                result = filterExpressionSlice(op, at, result);
                if (result.isEmpty()) {
                    throw new MixtiException(op.context + ": expression did not match: " + expr);
                }
                return result;
            }

            Matcher inst = Pattern.compile("^\\?\\s+instanceof\\s+(\\w+)$").matcher(expr);
            if (inst.matches()) {
                String id = inst.group(1);
                MixinDefinition.ExpressionDefinition typeDef = def.expressionDefinitions.get(id);
                if (typeDef == null || typeDef.types.isEmpty()) {
                    throw new MixtiException(op.context + ": expression type definition not found: " + id);
                }
                String internal = typeDef.types.get(0).getInternalName();
                for (AbstractInsnNode raw : original) {
                    if (raw instanceof TypeInsnNode t && t.getOpcode() == INSTANCEOF
                            && t.desc.equals(internal)) {
                        result.add(new ExpressionPoint(raw, BOOLEAN_TYPE, ExpressionKind.VALUE,
                                expr, null, false, null));
                    }
                }
                result = filterExpressionSlice(op, at, result);
                if (result.isEmpty()) {
                    throw new MixtiException(op.context + ": expression did not match: " + expr);
                }
                return result;
            }

            Matcher minAdd = Pattern.compile("^(\\w+)\\((-?\\d+),\\s*this\\.(\\w+)\\s*\\+\\s*(-?\\d+)\\)$")
                    .matcher(expr);
            if (minAdd.matches()) {
                String methodId = minAdd.group(1);
                int firstArg = Integer.parseInt(minAdd.group(2));
                String fieldId = minAdd.group(3);
                int addAmount = Integer.parseInt(minAdd.group(4));
                MixinDefinition.ExpressionDefinition methodDef = def.expressionDefinitions.get(methodId);
                MixinDefinition.ExpressionDefinition fieldExprDef = def.expressionDefinitions.get(fieldId);
                if (methodDef == null || methodDef.methods.isEmpty() || fieldExprDef == null
                        || fieldExprDef.fields.isEmpty()) {
                    throw new MixtiException(op.context + ": expression definition not found: " + expr);
                }
                InvokePattern pattern = parseMethodSelector(methodDef.methods.get(0), op.context);
                FieldTarget ft = parseFieldTarget(fieldExprDef.fields.get(0), op.context);
                for (AbstractInsnNode raw : original) {
                    if (!(raw instanceof MethodInsnNode m) || !pattern.matches(m)) continue;
                    AbstractInsnNode add = previousReal(raw);
                    if (add == null || add.getOpcode() != IADD) continue;
                    AbstractInsnNode addConstNode = previousReal(add);
                    ConstantInfo addCi = addConstNode == null ? null : constantInfo(addConstNode);
                    if (addCi == null || !(addCi.value instanceof Integer ai) || ai != addAmount) continue;
                    AbstractInsnNode fieldNode = previousReal(addConstNode);
                    if (!(fieldNode instanceof FieldInsnNode f) || f.getOpcode() != GETFIELD
                            || !f.owner.equals(ft.owner) || !f.name.equals(ft.name)
                            || !f.desc.equals(ft.desc)) continue;
                    AbstractInsnNode receiver = previousReal(fieldNode);
                    if (!(receiver instanceof VarInsnNode rv) || rv.getOpcode() != ALOAD || rv.var != 0) continue;
                    AbstractInsnNode firstConstNode = previousReal(receiver);
                    ConstantInfo firstCi = firstConstNode == null ? null : constantInfo(firstConstNode);
                    if (firstCi == null || !(firstCi.value instanceof Integer fi) || fi != firstArg) continue;
                    result.add(new ExpressionPoint(raw, Type.INT_TYPE, ExpressionKind.VALUE,
                            expr, null, false, null));
                }
                result = filterExpressionSlice(op, at, result);
                if (result.isEmpty()) {
                    if (op.spec.require) {
                        throw new MixtiException(op.context + ": expression did not match: " + expr);
                    }
                    return result;
                }
                return result;
            }

            MixinDefinition.ExpressionDefinition fieldDef = def.expressionDefinitions.get(expr);
            if (fieldDef != null && !fieldDef.fields.isEmpty()) {
                FieldTarget ft = parseFieldTarget(fieldDef.fields.get(0), op.context);
                for (AbstractInsnNode raw : original) {
                    if (raw instanceof FieldInsnNode f
                            && f.owner.equals(ft.owner) && f.name.equals(ft.name)
                            && f.desc.equals(ft.desc)) {
                        result.add(new ExpressionPoint(raw, Type.getType(f.desc),
                                ExpressionKind.VALUE, expr, null, false, null));
                    }
                }
                result = filterExpressionSlice(op, at, result);
                if (result.isEmpty()) {
                    throw new MixtiException(op.context + ": expression did not match: " + expr);
                }
                return result;
            }

            Matcher unaryCmp = Pattern.compile(
                    "^-\\s*(\\w+)\\.(\\w+)\\s*(<=|>=|<|>|==|!=)\\s*\\?$").matcher(expr);
            if (unaryCmp.matches()) {
                String localId = unaryCmp.group(1);
                String fieldId = unaryCmp.group(2);
                String unaryCmpOp = unaryCmp.group(3);
                int expectedJump = switch (unaryCmpOp) {
                    case "<=" -> IFLE;
                    case "<" -> IFLT;
                    case ">=" -> IFGE;
                    case ">" -> IFGT;
                    case "==" -> IFEQ;
                    default -> IFNE;
                };
                MixinDefinition.ExpressionDefinition localDef = def.expressionDefinitions.get(localId);
                MixinDefinition.ExpressionDefinition unaryFieldDef = def.expressionDefinitions.get(fieldId);
                FieldTarget ft = null;
                if (unaryFieldDef != null && !unaryFieldDef.fields.isEmpty()) {
                    ft = parseFieldTarget(unaryFieldDef.fields.get(0), op.context);
                }
                if (ft != null && (localDef == null || !localDef.locals.isEmpty())) {
                    for (AbstractInsnNode raw : original) {
                        if (!(raw instanceof JumpInsnNode jump) || jump.getOpcode() != expectedJump) continue;
                        AbstractInsnNode prev = previousReal(jump);
                        if (prev == null || prev.getOpcode() != DCMPG && prev.getOpcode() != DCMPL) continue;
                        boolean fieldBefore = false;
                        for (AbstractInsnNode scan = prev.getPrevious(); scan != null; scan = scan.getPrevious()) {
                            if (scan instanceof FieldInsnNode f && f.getOpcode() == GETFIELD
                                    && f.owner.equals(ft.owner) && f.name.equals(ft.name)
                                    && f.desc.equals(ft.desc)) {
                                fieldBefore = true;
                                break;
                            }
                            if (scan instanceof LabelNode || scan instanceof LineNumberNode) continue;
                            if (scan instanceof JumpInsnNode || scan instanceof org.objectweb.asm.tree.InsnNode
                                    && scan.getOpcode() == RETURN) {
                                break;
                            }
                        }
                        if (!fieldBefore) continue;
                        result.add(new ExpressionPoint(jump, BOOLEAN_TYPE, ExpressionKind.COMPARISON,
                                expr, unaryCmpOp, true, jump));
                    }
                    result = filterExpressionSlice(op, at, result);
                    if (result.isEmpty()) {
                        if (!op.spec.require) return result;
                        throw new MixtiException(op.context + ": expression did not match: " + expr);
                    }
                    return result;
                }
            }

            throw new MixtiException(op.context + ": unsupported expression: " + expr);
        }

        private boolean lambdaMatches(InvokeDynamicInsnNode indy, InvokePattern pattern) {
            Handle bsm = indy.bsm;
            if (bsm == null || !LAMBDA_METAFACTORY.equals(bsm.getOwner())) return false;
            if (indy.bsmArgs == null) return false;
            for (Object arg : indy.bsmArgs) {
                if (arg instanceof Handle h) {
                    if (h.getName().equals(pattern.name) && h.getDesc().equals(pattern.desc)
                            && h.getOwner().equals(pattern.owner)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private java.util.Set<Integer> definitionLocalSlots(MixinDefinition.ExpressionDefinition def,
                                                            AbstractInsnNode point, int pointIndex) {
            java.util.Set<Integer> slots = new LinkedHashSet<>();
            for (MixinDefinition.LocalSugar sugar : def.locals) {
                List<LocalCandidate> candidates = collectLocalCandidates(point, pointIndex, sugar.argsOnly, false);
                List<LocalCandidate> matches = new ArrayList<>();
                for (LocalCandidate c : candidates) {
                    if (sugar.index >= 0 && c.slot != sugar.index) continue;
                    if (!sugar.names.isEmpty() && !sugar.names.contains(c.name)) continue;
                    if (sugar.names.isEmpty() && sugar.explicitType != null
                            && !c.type.equals(sugar.explicitType)) continue;
                    matches.add(c);
                }
                if (sugar.ordinal >= 0 && sugar.ordinal >= matches.size()) continue;
                int ordinal = sugar.ordinal >= 0 ? sugar.ordinal : 0;
                if (ordinal < matches.size()) {
                    slots.add(matches.get(ordinal).slot);
                    if (sugar.ordinal < 0) {
                        // A definition without an explicit ordinal is used by name; keep only the first match.
                        break;
                    }
                }
            }
            return slots;
        }

        private record SliceRange(int from, int to) {
        }

        private SliceRange sliceRange(MixinDefinition.AtSpec at, String context) {
            if (at.sliceSpec == null) return null;
            int from;
            int to;
            try {
                from = findSliceBoundary(at.sliceSpec.from, context, -1);
                to = findSliceBoundary(at.sliceSpec.to, context, from);
            } catch (MixtiException e) {
                if (!lenient) throw e;
                // In lenient mode a slice anchored on a method removed or renamed in the
                // current game version degrades to the whole method when the injection
                // point has an explicit ordinal to keep it unambiguous.
                if (at.ordinal >= 0) return null;
                throw e;
            }
            if (from < 0 && "-1".equals("")) return null;
            if (to < from) {
                throw new MixtiException(context + ": invalid @Slice bounds " + from + ".." + to);
            }
            return new SliceRange(from, to);
        }

        private boolean inSlice(SliceRange range, AbstractInsnNode node) {
            if (range == null) return true;
            int idx = indexOf(node);
            return idx > range.from && idx < range.to;
        }

        private List<ExpressionPoint> filterExpressionSlice(ResolvedOp op, MixinDefinition.AtSpec at,
                                                           List<ExpressionPoint> points) {
            SliceRange range = sliceRange(at, op.context);
            List<ExpressionPoint> filtered = points;
            if (range != null) {
                filtered = new ArrayList<>();
                for (ExpressionPoint p : points) {
                    if (inSlice(range, p.node)) filtered.add(p);
                }
            }
            if (at.value.endsWith(":LAST") && filtered.size() > 1) {
                return List.of(filtered.get(filtered.size() - 1));
            }
            return filtered;
        }

        private int findSliceBoundary(MixinDefinition.AtSpec at, String context, int minIndex) {
            switch (at.value) {
                case "HEAD" -> { return -1; }
                case "TAIL" -> { return original.size(); }
                case "RETURN" -> {
                    AbstractInsnNode last = null;
                    for (AbstractInsnNode n : original) {
                        if (isReturnInsn(n)) {
                            last = n;
                            if (indexOf(n) > minIndex) break;
                        }
                    }
                    if (last == null) throw new MixtiException(context + ": @Slice RETURN point not found");
                    return indexOf(last);
                }
                case "INVOKE", "INVOKE_ASSIGN" -> {
                    InvokePattern p = parseInvokePattern(at, context);
                    int count = 0;
                    int found = -1;
                    for (AbstractInsnNode raw : original) {
                        if (!(raw instanceof MethodInsnNode inv) || !p.matches(inv)) continue;
                        int cur = count++;
                        int idx = indexOf(inv);
                        if (at.ordinal >= 0) {
                            if (cur == at.ordinal) { found = idx; break; }
                        } else if (idx > minIndex) {
                            found = idx;
                            break;
                        }
                    }
                    if (found < 0) {
                        throw new MixtiException(context + ": @Slice point did not match " + at.value + " "
                                + p.owner + "." + p.name + p.desc);
                    }
                    return found;
                }
                case "NEW" -> {
                    NewTarget target = parseNewTarget(at.target, context);
                    NewMatch match = findNewMatches(target, at.ordinal, context).get(0);
                    return indexOf(match.newNode);
                }
                case "FIELD" -> {
                    FieldTarget target = parseFieldTarget(at.target, context);
                    int count = 0;
                    int found = -1;
                    for (AbstractInsnNode raw : original) {
                        if (!(raw instanceof FieldInsnNode f)) continue;
                        if (!f.owner.equals(target.owner) || !f.name.equals(target.name)
                                || !f.desc.equals(target.desc)) continue;
                        if (at.opcode >= 0 && f.getOpcode() != at.opcode) continue;
                        int cur = count++;
                        int idx = indexOf(f);
                        if (at.ordinal >= 0) {
                            if (cur == at.ordinal) { found = idx; break; }
                        } else if (idx > minIndex) {
                            found = idx;
                            break;
                        }
                    }
                    if (found < 0) throw new MixtiException(context + ": @Slice FIELD point did not match " + at.target);
                    return found;
                }
                case "CONSTANT" -> {
                    int count = 0;
                    int found = -1;
                    for (AbstractInsnNode raw : original) {
                        ConstantInfo ci = constantInfo(raw);
                        if (ci == null) continue;
                        if (at.constant != null && !constantMatches(at.constant, ci)) continue;
                        if (at.constant == null && at.target != null && !at.target.isEmpty()
                                && !at.target.equals(String.valueOf(ci.value))) continue;
                        int cur = count++;
                        int idx = indexOf(raw);
                        if (at.ordinal >= 0) {
                            if (cur == at.ordinal) { found = idx; break; }
                        } else if (idx > minIndex) {
                            found = idx;
                            break;
                        }
                    }
                    if (found < 0) throw new MixtiException(context + ": @Slice CONSTANT point did not match");
                    return found;
                }
                default -> throw new MixtiException(context + ": unsupported @Slice point " + at.value);
            }
        }

        private void patchNonInvokeModifyExpressions() {
            for (ResolvedOp op : ops) {
                MixinDefinition.Kind kind = op.spec.kind;
                if (kind != MixinDefinition.Kind.MODIFY_EXPRESSION_VALUE
                        && kind != MixinDefinition.Kind.WRAP_OPERATION
                        && kind != MixinDefinition.Kind.REDIRECT
                        && kind != MixinDefinition.Kind.WRAP_WITH_CONDITION) {
                    continue;
                }
                for (MixinDefinition.AtSpec at : op.spec.ats) {
                    try {
                    switch (at.value) {
                        case "INVOKE" -> {
                        }
                        case "NEW" -> {
                            if (kind != MixinDefinition.Kind.MODIFY_EXPRESSION_VALUE) continue;
                            NewTarget target = parseNewTarget(at.target, op.context);
                            SliceRange range = sliceRange(at, op.context);
                            for (NewMatch match : findNewMatches(target, at.ordinal, op.context)) {
                                if (!inSlice(range, match.newNode)) continue;
                                Type type = Type.getObjectType(target.owner);
                                InsnList code = new InsnList();
                                emitModifyValueAfter(code, op, type, match.initNode, indexOf(match.initNode));
                                method.instructions.insert(match.initNode, code);
                            }
                        }
                        case "FIELD" -> patchFieldValueOperation(op, at);
                        case "CONSTANT" -> {
                            if (kind != MixinDefinition.Kind.MODIFY_EXPRESSION_VALUE) {
                                throw new MixtiException(op.context + ": unsupported @At(\"CONSTANT\") for " + kind);
                            }
                            SliceRange range = sliceRange(at, op.context);
                            int count = 0;
                            int matched = 0;
                            for (AbstractInsnNode raw : original) {
                                if (!inSlice(range, raw)) continue;
                                ConstantInfo ci = constantInfo(raw);
                                if (ci == null) continue;
                                if (at.constant != null) {
                                    if (!constantMatches(at.constant, ci)) continue;
                                } else if (at.target != null && !at.target.isEmpty()) {
                                    if (!at.target.equals(String.valueOf(ci.value))) continue;
                                }
                                int cur = count++;
                                if (at.ordinal >= 0 && cur != at.ordinal) continue;
                                matched++;
                                InsnList code = new InsnList();
                                emitModifyValueAfter(code, op, ci.type, raw, indexOf(raw));
                                method.instructions.insert(raw, code);
                            }
                            if (matched == 0) {
                                throw new MixtiException(op.context
                                        + ": @ModifyExpressionValue CONSTANT point did not match");
                            }
                        }
                        case "MIXINEXTRAS:EXPRESSION", "MIXINEXTRAS:EXPRESSION:LAST" -> {
                            List<ExpressionPoint> points = findExpressionPoints(op, at);
                            for (ExpressionPoint ep : points) {
                                if (kind == MixinDefinition.Kind.MODIFY_EXPRESSION_VALUE) {
                                    if (ep.kind == ExpressionKind.VALUE) {
                                        InsnList code = new InsnList();
                                        emitModifyValueAfter(code, op, ep.valueType, ep.node, indexOf(ep.node));
                                        method.instructions.insert(ep.node, code);
                                    } else if (ep.kind == ExpressionKind.ASSIGN_FIELD) {
                                        InsnList code = new InsnList();
                                        emitModifyValueAfter(code, op, ep.valueType, ep.node, indexOf(ep.node));
                                        method.instructions.insertBefore(ep.node, code);
                                    } else if (ep.kind == ExpressionKind.COMPARISON) {
                                        patchComparisonExpression(op, ep);
                                    } else {
                                        throw new MixtiException(op.context
                                                + ": @ModifyExpressionValue does not support expression: " + ep.expression);
                                    }
                                } else if (kind == MixinDefinition.Kind.WRAP_OPERATION
                                        && ep.kind == ExpressionKind.VALUE) {
                                    emitExpressionWrapAfter(op, ep);
                                } else {
                                    throw new MixtiException(op.context + ": unsupported expression operation "
                                            + kind + " for " + ep.expression);
                                }
                            }
                        }
                        default -> {
                            if (kind == MixinDefinition.Kind.MODIFY_EXPRESSION_VALUE
                                    || kind == MixinDefinition.Kind.WRAP_OPERATION) {
                                throw new MixtiException(op.context
                                        + ": unsupported @At point: " + at.value);
                            }
                        }
                    }
                    } catch (RuntimeException e) {
                        if (!lenient) throw e;
                        warnSkipped("Skipping expression operation in " + op.context + ": " + e.getMessage());
                    }
                }
            }
        }

        private void patchFieldValueOperation(ResolvedOp op, MixinDefinition.AtSpec at) {
            MixinDefinition.Kind kind = op.spec.kind;
            FieldTarget target = parseFieldTarget(at.target, op.context);
            SliceRange range = sliceRange(at, op.context);
            int count = 0;
            int matched = 0;
            for (AbstractInsnNode raw : original) {
                if (!(raw instanceof FieldInsnNode field)) continue;
                if (!field.owner.equals(target.owner) || !field.name.equals(target.name)
                        || !field.desc.equals(target.desc)) continue;
                if (at.opcode >= 0 && field.getOpcode() != at.opcode) continue;
                if (!inSlice(range, field)) continue;
                int cur = count++;
                if (at.ordinal >= 0 && cur != at.ordinal) continue;
                matched++;
                if (!method.instructions.contains(field)) continue;
                Type fieldType = Type.getType(field.desc);
                int opcode = field.getOpcode();
                if (kind == MixinDefinition.Kind.MODIFY_EXPRESSION_VALUE) {
                    if (opcode != GETFIELD && opcode != GETSTATIC) {
                        throw new MixtiException(op.context
                                + ": @ModifyExpressionValue FIELD supports GETFIELD/GETSTATIC");
                    }
                    InsnList code = new InsnList();
                    emitModifyValueAfter(code, op, fieldType, field, indexOf(field));
                    method.instructions.insert(field, code);
                    continue;
                }
                if (kind == MixinDefinition.Kind.WRAP_WITH_CONDITION) {
                    if (opcode != PUTFIELD && opcode != PUTSTATIC) {
                        throw new MixtiException(op.context
                                + ": @WrapWithCondition FIELD supports PUTFIELD/PUTSTATIC");
                    }
                    List<Type> writeOperands = new ArrayList<>();
                    if (opcode == PUTFIELD) {
                        writeOperands.add(Type.getObjectType(field.owner));
                    }
                    writeOperands.add(fieldType);
                    validateOperandParams(op, writeOperands);
                    InsnList code = new InsnList();
                    List<Integer> slots = spillOperands(code, writeOperands);
                    List<ValueSlot> sources = new ArrayList<>();
                    for (int i = 0; i < writeOperands.size(); i++) {
                        sources.add(new ValueSlot(writeOperands.get(i), slots.get(i)));
                    }
                    sources = appendCapturedTargetSources(op, sources);
                    emitHandlerCall(code, op, sources, -1, null, null, field, indexOf(field), null);
                    LabelNode skip = new LabelNode();
                    code.add(new JumpInsnNode(IFEQ, skip));
                    loadOperands(code, writeOperands, slots);
                    code.add(new FieldInsnNode(opcode, field.owner, field.name, field.desc));
                    code.add(skip);
                    method.instructions.insertBefore(field, code);
                    method.instructions.remove(field);
                    continue;
                }
                List<Type> operandTypes = new ArrayList<>();
                Type resultType;
                switch (opcode) {
                    case GETSTATIC -> resultType = fieldType;
                    case GETFIELD -> {
                        operandTypes.add(Type.getObjectType(field.owner));
                        resultType = fieldType;
                    }
                    case PUTSTATIC -> {
                        operandTypes.add(fieldType);
                        resultType = VOID_TYPE;
                    }
                    case PUTFIELD -> {
                        operandTypes.add(Type.getObjectType(field.owner));
                        operandTypes.add(fieldType);
                        resultType = VOID_TYPE;
                    }
                    default -> throw new MixtiException(op.context + ": unsupported field opcode " + opcode);
                }
                validateOperandParams(op, operandTypes);
                if (!op.handler.returnType.equals(resultType)) {
                    throw new MixtiException(op.context + ": field wrapper return type mismatch: "
                            + op.handler.returnType + " vs " + resultType);
                }
                InsnList code = new InsnList();
                List<Integer> slots = spillOperands(code, operandTypes);
                List<ValueSlot> sources = new ArrayList<>();
                for (int i = 0; i < operandTypes.size(); i++) {
                    sources.add(new ValueSlot(operandTypes.get(i), slots.get(i)));
                }
                sources = appendCapturedTargetSources(op, sources);
                if (kind == MixinDefinition.Kind.WRAP_OPERATION) {
                    emitHandlerCall(code, op, sources, -1, null, o -> {
                        o.add(new LdcInsnNode(Type.getObjectType(field.owner)));
                        o.add(new LdcInsnNode(field.name));
                        o.add(new LdcInsnNode(field.desc));
                        AsmUtil.pushInt(o, opcode);
                        AsmUtil.invokeStatic(o, WRAP_SUPPORT, "createField",
                                "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;I)"
                                        + "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;");
                    }, field, indexOf(field), null);
                } else {
                    emitHandlerCall(code, op, sources, -1, null, null, field, indexOf(field), null);
                }
                method.instructions.insertBefore(field, code);
                method.instructions.remove(field);
            }
            if (matched == 0) {
                throw new MixtiException(op.context + ": field injection point did not match: " + at.target);
            }
        }

        private void emitExpressionWrapAfter(ResolvedOp op, ExpressionPoint ep) {
            ResolvedHandler h = op.handler;
            Type type = ep.valueType;
            validateOperandParams(op, List.of());
            if (!h.returnType.equals(type)) {
                throw new MixtiException(op.context + ": @WrapOperation expression return type mismatch: "
                        + h.returnType + " vs " + type);
            }
            int temp = alloc(type);
            InsnList code = new InsnList();
            AsmUtil.store(code, type, temp);
            List<ValueSlot> sources = appendCapturedTargetSources(op, List.of());
            emitHandlerCall(code, op, sources, -1, null, o -> {
                AsmUtil.load(o, type, temp);
                AsmUtil.box(o, type);
                AsmUtil.invokeStatic(o, WRAP_SUPPORT, "capture",
                        "(Ljava/lang/Object;)Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;");
            }, ep.node, indexOf(ep.node), null);
            method.instructions.insert(ep.node, code);
        }

        private void emitModifyValueAfter(InsnList code, ResolvedOp op, Type type,
                                          AbstractInsnNode point, int pointIndex) {
            ResolvedHandler h = op.handler;
            Type p0 = firstNormalType(h);
            if (!p0.equals(type) || !h.returnType.equals(type)) {
                throw new MixtiException(op.context + ": @ModifyExpressionValue type mismatch: expected "
                        + type + " but handler is " + p0 + " -> " + h.returnType);
            }
            int temp = alloc(type);
            AsmUtil.store(code, type, temp);
            validateCapturedTargetArgs(op, 1);
            List<ValueSlot> sources = appendCapturedTargetSources(op, List.of(new ValueSlot(type, temp)));
            emitHandlerCall(code, op, sources, -1, null, null,
                    point, pointIndex, null);
        }

        private void patchComparisonExpression(ResolvedOp op, ExpressionPoint ep) {
            if (ep.jump == null || !method.instructions.contains(ep.jump)) return;
            ResolvedHandler h = op.handler;
            Type p0 = firstNormalType(h);
            if (!p0.equals(BOOLEAN_TYPE) || !h.returnType.equals(BOOLEAN_TYPE)) {
                throw new MixtiException(op.context
                        + ": @ModifyExpressionValue comparison handler must be (boolean) -> boolean");
            }
            LabelNode trueLabel = new LabelNode();
            LabelNode endLabel = new LabelNode();
            InsnList code = new InsnList();
            boolean genericComparison = false;
            if (ep.compareOp != null && (ep.compareOp.equals("<=") || ep.compareOp.equals("<")
                    || ep.compareOp.equals(">=") || ep.compareOp.equals(">")
                    || ep.compareOp.equals("==") || ep.compareOp.equals("!="))) {
                int branchOp = switch (ep.compareOp) {
                    case "<=" -> IFLE;
                    case "<" -> IFLT;
                    case ">=" -> IFGE;
                    case ">" -> IFGT;
                    case "==" -> IFEQ;
                    default -> IFNE;
                };
                AbstractInsnNode prev = previousReal(ep.jump);
                if (prev != null && (prev.getOpcode() == DCMPG || prev.getOpcode() == DCMPL)) {
                    code.add(new JumpInsnNode(branchOp, trueLabel));
                    code.add(new InsnNode(ICONST_0));
                    code.add(new JumpInsnNode(GOTO, endLabel));
                    code.add(trueLabel);
                    code.add(new InsnNode(ICONST_1));
                    code.add(endLabel);
                    genericComparison = true;
                }
            }
            if (!genericComparison) {
                if ("!=".equals(ep.compareOp)) {
                    code.add(new JumpInsnNode(IFNONNULL, trueLabel));
                } else {
                    code.add(new JumpInsnNode(IFNULL, trueLabel));
                }
                code.add(new InsnNode(ICONST_0));
                code.add(new JumpInsnNode(GOTO, endLabel));
                code.add(trueLabel);
                code.add(new InsnNode(ICONST_1));
                code.add(endLabel);
            }
            int temp = alloc(BOOLEAN_TYPE);
            AsmUtil.store(code, BOOLEAN_TYPE, temp);
            emitHandlerCall(code, op, List.of(new ValueSlot(BOOLEAN_TYPE, temp)), -1, null, null,
                    ep.node, indexOf(ep.node), null);
            code.add(new JumpInsnNode(ep.takenWhenTrue ? IFNE : IFEQ, ep.jump.label));
            method.instructions.insertBefore(ep.jump, code);
            method.instructions.remove(ep.jump);
        }

        private void patchNewRedirects() {
            IdentityHashMap<AbstractInsnNode, NewGroup> byInit = new IdentityHashMap<>();
            List<NewGroup> groups = new ArrayList<>();
            for (ResolvedOp op : ops) {
                boolean redirect = op.spec.kind == MixinDefinition.Kind.REDIRECT;
                boolean wrap = op.spec.kind == MixinDefinition.Kind.WRAP_OPERATION;
                if (!redirect && !wrap) continue;
                for (MixinDefinition.AtSpec at : op.spec.ats) {
                    if (!"NEW".equals(at.value)) continue;
                    try {
                        NewTarget target = parseNewTarget(at.target, op.context);
                        for (NewMatch match : findNewMatches(target, at.ordinal, op.context)) {
                            NewGroup group = byInit.get(match.initNode);
                            if (group == null) {
                                group = new NewGroup(match);
                                byInit.put(match.initNode, group);
                                groups.add(group);
                            }
                            group.ops.add(op);
                        }
                    } catch (RuntimeException e) {
                        if (!lenient) throw e;
                        warnSkipped("Skipping NEW operation in " + op.context + ": " + e.getMessage());
                    }
                }
            }
            for (NewGroup group : groups) {
                try {
                    emitNewGroup(group);
                } catch (RuntimeException e) {
                    if (!lenient) throw e;
                    ResolvedOp first = group.ops.isEmpty() ? null : group.ops.get(0);
                    warnSkipped("Skipping NEW operation"
                            + (first == null ? "" : " in " + first.context) + ": " + e.getMessage());
                }
            }
        }

        private void emitNewGroup(NewGroup group) {
            NewMatch match = group.match;
            Type ownerType = Type.getObjectType(match.initNode.owner);
            Type[] args = Type.getArgumentTypes(match.initNode.desc);
            List<Type> operandTypes = new ArrayList<>();
            Collections.addAll(operandTypes, args);
            List<ResolvedOp> redirects = new ArrayList<>();
            List<ResolvedOp> wraps = new ArrayList<>();
            for (ResolvedOp op : group.ops) {
                ResolvedHandler h = op.handler;
                if (!h.returnType.equals(ownerType)) {
                    throw new MixtiException(op.context + ": NEW operation return type mismatch: "
                            + h.returnType + " vs " + ownerType.getClassName());
                }
                validateOperandParams(op, operandTypes);
                if (op.spec.kind == MixinDefinition.Kind.REDIRECT) redirects.add(op);
                else wraps.add(op);
            }
            if (redirects.size() > 1) {
                throw new MixtiException(redirects.get(0).context
                        + ": multiple @Redirect handlers target the same constructor invocation");
            }
            InsnList code = new InsnList();
            List<Integer> slots = spillOperands(code, operandTypes);
            List<ValueSlot> baseSources = new ArrayList<>();
            for (int i = 0; i < operandTypes.size(); i++) {
                baseSources.add(new ValueSlot(operandTypes.get(i), slots.get(i)));
            }
            if (!redirects.isEmpty()) {
                ResolvedOp redirect = redirects.get(0);
                emitHandlerCall(code, redirect,
                        appendCapturedTargetSources(redirect, baseSources),
                        -1, null, null, match.initNode, indexOf(match.initNode), null);
                if (!wraps.isEmpty()) {
                    int resultSlot = alloc(ownerType);
                    AsmUtil.store(code, ownerType, resultSlot);
                    for (int i = 0; i < wraps.size(); i++) {
                        ResolvedOp wrap = wraps.get(i);
                        emitHandlerCall(code, wrap,
                                appendCapturedTargetSources(wrap, baseSources),
                                -1, null,
                                o -> {
                                    o.add(new VarInsnNode(ALOAD, resultSlot));
                                    AsmUtil.invokeStatic(o, WRAP_SUPPORT, "capture",
                                            "(Ljava/lang/Object;)Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;");
                                },
                                match.initNode, indexOf(match.initNode), null);
                        if (i + 1 < wraps.size()) {
                            AsmUtil.store(code, ownerType, resultSlot);
                        }
                    }
                }
            } else if (!wraps.isEmpty()) {
                int resultSlot = wraps.size() > 1 ? alloc(ownerType) : -1;
                for (int i = 0; i < wraps.size(); i++) {
                    ResolvedOp wrap = wraps.get(i);
                    final int slot = resultSlot;
                    final boolean first = i == 0;
                    emitHandlerCall(code, wrap,
                            appendCapturedTargetSources(wrap, baseSources),
                            -1, null,
                            o -> {
                                if (first) {
                                    o.add(new LdcInsnNode(ownerType));
                                    o.add(new LdcInsnNode(match.initNode.desc));
                                    AsmUtil.invokeStatic(o, WRAP_SUPPORT, "createConstructor",
                                            "(Ljava/lang/Class;Ljava/lang/String;)"
                                                    + "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;");
                                } else {
                                    o.add(new VarInsnNode(ALOAD, slot));
                                    AsmUtil.invokeStatic(o, WRAP_SUPPORT, "capture",
                                            "(Ljava/lang/Object;)Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;");
                                }
                            },
                            match.initNode, indexOf(match.initNode), null);
                    if (i + 1 < wraps.size()) {
                        AsmUtil.store(code, ownerType, resultSlot);
                    }
                }
            }
            if (!match.hadDup) {
                code.add(new InsnNode(POP));
            }
            method.instructions.insertBefore(match.initNode, code);
            method.instructions.remove(match.initNode);
            if (match.hadDup) {
                AbstractInsnNode dup = nextReal(match.newNode);
                if (dup != null && dup.getOpcode() == DUP) {
                    method.instructions.remove(dup);
                }
            }
            method.instructions.remove(match.newNode);
        }

        private static final class NewGroup {
            final NewMatch match;
            final List<ResolvedOp> ops = new ArrayList<>();

            NewGroup(NewMatch match) {
                this.match = match;
            }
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
            if (wrapOps.size() > 1) {
                throw new MixtiException(wrapOps.get(0).context + ": multiple @WrapMethod handlers");
            }
            ResolvedOp op = wrapOps.get(0);
            List<ResolvedOp> others = new ArrayList<>(ops);
            others.remove(op);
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
            if (!others.isEmpty()) {
                new MethodPatcher(target, originalCopy, others, targetType, loader).patch();
            }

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
                try {
                    new MethodPatcher(target, method, others, targetType, loader).patch();
                } catch (RuntimeException e) {
                    if (!lenient) {
                        throw new MixtiException(op.context
                                + ": @Overwrite cannot be combined with other operations on the same method", e);
                    }
                    warnSkipped("Skipping other operations combined with @Overwrite in " + op.context
                            + ": " + e.getMessage());
                }
            }
        }

        // -- HEAD and ModifyVariable -------------------------------------

        private void patchInjectHeadAndVariables() {
            if (headAnchor == null) return;
            for (ResolvedOp op : ops) {
                if (op.spec.kind == MixinDefinition.Kind.INJECT) {
                    for (MixinDefinition.AtSpec at : op.spec.ats) {
                        if (!"HEAD".equals(at.value)) continue;
                        try {
                            InsnList code = new InsnList();
                            emitInjectHead(code, op, headAnchor);
                            method.instructions.insertBefore(headAnchor, code);
                        } catch (RuntimeException e) {
                            if (!lenient) throw e;
                            warnSkipped("Skipping HEAD injection in " + op.context + ": " + e.getMessage());
                        }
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
            List<ValueSlot> normals = injectNormalSources(op, point);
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

        private enum PointMode { LOCAL, LOAD, STORE }

        private record PointSpec(AbstractInsnNode node, int index, boolean after, PointMode mode) {
        }

        private void patchModifyVariables() {
            for (ResolvedOp op : ops) {
                if (op.spec.kind != MixinDefinition.Kind.MODIFY_VARIABLE) continue;
                for (MixinDefinition.AtSpec at : op.spec.ats) {
                    try {
                        for (PointSpec ps : resolveModifyVariablePoints(op, at)) {
                            InsnList code = new InsnList();
                            if (ps.mode == PointMode.LOCAL) {
                                emitModifyVariableAt(code, op, ps.node, ps.index);
                            } else {
                                emitStackModifyVariable(code, op, ps.node, ps.index);
                            }
                            if (ps.after) {
                                method.instructions.insert(ps.node, code);
                            } else {
                                method.instructions.insertBefore(ps.node, code);
                            }
                        }
                    } catch (RuntimeException e) {
                        if (!lenient) throw e;
                        warnSkipped("Skipping @ModifyVariable in " + op.context + ": " + e.getMessage());
                    }
                }
            }
        }

        private List<PointSpec> resolveModifyVariablePoints(ResolvedOp op, MixinDefinition.AtSpec at) {
            List<PointSpec> result = new ArrayList<>();
            switch (at.value) {
                case "HEAD" -> {
                    if (headAnchor != null) result.add(new PointSpec(headAnchor, indexOf(headAnchor), false, PointMode.LOCAL));
                }
                case "INVOKE" -> {
                    InvokePattern pattern = parseInvokePattern(at, op.context);
                    SliceRange range = sliceRange(at, op.context);
                    int count = 0;
                    int matched = 0;
                    boolean after = "AFTER".equals(at.shift);
                    for (AbstractInsnNode raw : original) {
                        if (!(raw instanceof MethodInsnNode inv)) continue;
                        if (!pattern.matches(inv) || !inSlice(range, inv)) continue;
                        int cur = count++;
                        if (at.ordinal >= 0 && cur != at.ordinal) continue;
                        matched++;
                        int idx = indexOf(inv) + (after ? 1 : 0);
                        result.add(new PointSpec(inv, idx, after, PointMode.LOCAL));
                    }
                    if (matched == 0) {
                        throw new MixtiException(op.context + ": @ModifyVariable injection point did not match invocation "
                                + pattern.owner + "." + pattern.name + pattern.desc);
                    }
                }
                case "INVOKE_ASSIGN" -> {
                    InvokePattern pattern = parseInvokePattern(at, op.context);
                    SliceRange range = sliceRange(at, op.context);
                    int count = 0;
                    int matched = 0;
                    for (AbstractInsnNode raw : original) {
                        if (!(raw instanceof MethodInsnNode inv)) continue;
                        if (!pattern.matches(inv) || !inSlice(range, inv)) continue;
                        int cur = count++;
                        if (at.ordinal >= 0 && cur != at.ordinal) continue;
                        matched++;
                        Type retType = Type.getMethodType(inv.desc).getReturnType();
                        AbstractInsnNode store = findStoreAfter(inv, retType);
                        int idx = indexOf(store) + 1;
                        result.add(new PointSpec(store, idx, true, PointMode.LOCAL));
                    }
                    if (matched == 0) {
                        throw new MixtiException(op.context + ": @ModifyVariable INVOKE_ASSIGN did not match "
                                + pattern.owner + "." + pattern.name + pattern.desc);
                    }
                }
                case "NEW" -> {
                    NewTarget target = parseNewTarget(at.target, op.context);
                    List<NewMatch> matches = findNewMatches(target, at.ordinal, op.context);
                    SliceRange range = sliceRange(at, op.context);
                    boolean after = "AFTER".equals(at.shift);
                    for (NewMatch match : matches) {
                        if (!inSlice(range, match.newNode)) continue;
                        AbstractInsnNode point = after ? match.initNode : match.newNode;
                        int idx = indexOf(point) + (after ? 1 : 0);
                        result.add(new PointSpec(point, idx, after, PointMode.LOCAL));
                    }
                }
                case "FIELD" -> {
                    FieldTarget target = parseFieldTarget(at.target, op.context);
                    SliceRange range = sliceRange(at, op.context);
                    int count = 0;
                    int matched = 0;
                    boolean after = "AFTER".equals(at.shift);
                    for (AbstractInsnNode raw : original) {
                        if (!(raw instanceof FieldInsnNode field)) continue;
                        if (!field.owner.equals(target.owner) || !field.name.equals(target.name)
                                || !field.desc.equals(target.desc)) continue;
                        if (at.opcode >= 0 && field.getOpcode() != at.opcode) continue;
                        if (!inSlice(range, field)) continue;
                        int cur = count++;
                        if (at.ordinal >= 0 && cur != at.ordinal) continue;
                        matched++;
                        result.add(new PointSpec(field, indexOf(field) + (after ? 1 : 0), after, PointMode.LOCAL));
                    }
                    if (matched == 0) {
                        throw new MixtiException(op.context + ": @ModifyVariable FIELD point did not match: " + at.target);
                    }
                }
                case "LOAD", "STORE" -> {
                    ResolvedHandler handler = op.handler;
                    if (handler.normalCount < 1) {
                        throw new MixtiException(op.context + ": @ModifyVariable handler needs a value parameter");
                    }
                    Type paramType = firstNormalType(handler);
                    int slot = resolveLoadStoreSlot(op, paramType);
                    boolean store = "STORE".equals(at.value);
                    int count = 0;
                    int matched = 0;
                    for (AbstractInsnNode raw : original) {
                        if (!(raw instanceof VarInsnNode v) || v.var != slot) continue;
                        int opcode = v.getOpcode();
                        if (store) {
                            if (opcode < ISTORE || opcode > ASTORE) continue;
                        } else {
                            if (opcode < ILOAD || opcode > ALOAD) continue;
                        }
                        int cur = count++;
                        if (at.ordinal >= 0 && cur != at.ordinal) continue;
                        matched++;
                        if (store) {
                            result.add(new PointSpec(v, indexOf(v), false, PointMode.STORE));
                        } else {
                            result.add(new PointSpec(v, indexOf(v) + 1, true, PointMode.LOAD));
                        }
                    }
                    if (matched == 0) {
                        throw new MixtiException(op.context + ": @ModifyVariable " + at.value
                                + " point did not match local slot " + slot);
                    }
                }
                case "CONSTANT" -> {
                    SliceRange range = sliceRange(at, op.context);
                    int count = 0;
                    int matched = 0;
                    boolean after = "AFTER".equals(at.shift);
                    for (AbstractInsnNode raw : original) {
                        if (!inSlice(range, raw)) continue;
                        ConstantInfo ci = constantInfo(raw);
                        if (ci == null) continue;
                        if (at.constant != null) {
                            if (!constantMatches(at.constant, ci)) continue;
                        } else if (at.target != null && !at.target.isEmpty()) {
                            if (!at.target.equals(String.valueOf(ci.value))) continue;
                        }
                        int cur = count++;
                        if (at.ordinal >= 0 && cur != at.ordinal) continue;
                        matched++;
                        int idx = indexOf(raw) + (after ? 1 : 0);
                        result.add(new PointSpec(raw, idx, after, PointMode.LOCAL));
                    }
                    if (matched == 0) {
                        throw new MixtiException(op.context
                                + ": @ModifyVariable CONSTANT point did not match");
                    }
                }
                case "MIXINEXTRAS:EXPRESSION", "MIXINEXTRAS:EXPRESSION:LAST" -> {
                    List<ExpressionPoint> points = findExpressionPoints(op, at);
                    boolean after = "AFTER".equals(at.shift);
                    for (ExpressionPoint ep : points) {
                        if (ep.kind != ExpressionKind.ASSIGN) {
                            throw new MixtiException(op.context + ": @ModifyVariable expression requires an assignment expression: "
                                    + ep.expression);
                        }
                        int idx = indexOf(ep.node) + 1;
                        result.add(new PointSpec(ep.node, idx, after, PointMode.LOCAL));
                    }
                }
                default -> throw new MixtiException(op.context + ": @ModifyVariable does not support @At(\"" + at.value + "\")");
            }
            if (result.isEmpty()) {
                throw new MixtiException(op.context + ": @ModifyVariable injection point did not match");
            }
            return result;
        }

        private int resolveLoadStoreSlot(ResolvedOp op, Type paramType) {
            MixinDefinition.InjectionSpec spec = op.spec;
            if (spec.index >= 0) return spec.index;
            List<LocalCandidate> candidates = new ArrayList<>();
            java.util.Set<Integer> seen = new LinkedHashSet<>();
            java.util.Map<Integer, String> paramNames = new LinkedHashMap<>();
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
                candidates.add(new LocalCandidate(targetArgSlots[i], targetArgs[i], name, -1, Integer.MAX_VALUE));
                seen.add(targetArgSlots[i]);
            }
            if (method.localVariables != null) {
                for (LocalVariableNode lv : method.localVariables) {
                    boolean isArg = false;
                    for (int s : targetArgSlots) {
                        if (s == lv.index) { isArg = true; break; }
                    }
                    if (spec.argsOnly && !isArg) continue;
                    if (seen.contains(lv.index)) {
                        // keep earlier candidate (arg) if same slot
                        continue;
                    }
                    candidates.add(new LocalCandidate(lv.index, Type.getType(lv.desc), lv.name, -1, Integer.MAX_VALUE));
                    seen.add(lv.index);
                }
            }
            List<LocalCandidate> matches = new ArrayList<>();
            for (LocalCandidate c : candidates) {
                if (!c.type.equals(paramType)) continue;
                if (!spec.names.isEmpty() && !spec.names.contains(c.name)) continue;
                if (spec.ordinal >= 0) {
                    // ordinal here selects among matching local variables only when names are absent
                }
                matches.add(c);
            }
            if (matches.isEmpty()) {
                throw new MixtiException(op.context + ": @ModifyVariable could not find local for LOAD/STORE of type "
                        + paramType.getClassName() + (spec.names.isEmpty() ? "" : " named " + spec.names));
            }
            int ordinal = (!spec.names.isEmpty()) ? 0 : Math.max(0, spec.ordinal);
            if (ordinal >= matches.size()) {
                throw new MixtiException(op.context + ": @ModifyVariable local ordinal out of range");
            }
            return matches.get(ordinal).slot;
        }

        private void emitStackModifyVariable(InsnList out, ResolvedOp op, AbstractInsnNode point, int pointIndex) {
            ResolvedHandler handler = op.handler;
            if (handler.normalCount < 1) {
                throw new MixtiException(op.context + ": invalid @ModifyVariable handler");
            }
            Type type = firstNormalType(handler);
            int temp = alloc(type);
            AsmUtil.store(out, type, temp);
            validateCapturedTargetArgs(op, 1);
            List<ValueSlot> sources = appendCapturedTargetSources(op, List.of(new ValueSlot(type, temp)));
            emitHandlerCall(out, op, sources, -1, null, null, point, pointIndex, null);
        }

        private void emitModifyVariableAt(InsnList out, ResolvedOp op, AbstractInsnNode point, int pointIndex) {
            ResolvedHandler handler = op.handler;
            if (handler.normalCount < 1) {
                throw new MixtiException(op.context + ": invalid @ModifyVariable handler");
            }
            Type paramType = firstNormalType(handler);
            int slot = resolveModifyVariableSlot(op, paramType, point, pointIndex);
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
            validateCapturedTargetArgs(op, 1);
            List<ValueSlot> sources = appendCapturedTargetSources(op,
                    List.of(new ValueSlot(varType, temp)));
            emitHandlerCall(out, op, sources, -1, null, null,
                    point, pointIndex, null);
            AsmUtil.store(out, varType, slot);
        }

        private int resolveModifyVariableSlot(ResolvedOp op, Type handlerType, AbstractInsnNode point,
                                              int pointIndex) {
            MixinDefinition.InjectionSpec spec = op.spec;
            if (spec.index >= 0) {
                return spec.index;
            }
            List<LocalCandidate> candidates = collectLocalCandidates(point, pointIndex, spec.argsOnly, true);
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
                    emitHandlerCall(code, op, injectNormalSources(op, returnNode), callbackSlot,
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
                        emitHandlerCall(code, op, injectNormalSources(op, returnNode), callbackSlot,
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
                        emitHandlerCall(code, op, injectNormalSources(op, returnNode), -1,
                                null, null, returnNode, indexOf(returnNode), null);
                    }
                } else if (op.spec.kind == MixinDefinition.Kind.MODIFY_RETURN_VALUE) {
                    validateCapturedTargetArgs(op, 1);
                    List<ValueSlot> sources = appendCapturedTargetSources(op,
                            List.of(new ValueSlot(targetReturn, retSlot)));
                    emitHandlerCall(code, op, sources, -1,
                            null, null, returnNode, indexOf(returnNode), null);
                    AsmUtil.store(code, targetReturn, retSlot);
                }
                method.instructions.insertBefore(returnNode, code);
            }
            InsnList load = new InsnList();
            AsmUtil.load(load, targetReturn, retSlot);
            method.instructions.insertBefore(returnNode, load);
        }

        private List<ValueSlot> injectNormalSources(ResolvedOp op, AbstractInsnNode point) {
            ResolvedHandler handler = op.handler;
            List<ValueSlot> sources = new ArrayList<>();
            int prefix = Math.min(handler.normalCount, targetArgs.length);
            for (int i = 0; i < prefix; i++) {
                sources.add(new ValueSlot(targetArgs[i], targetArgSlots[i]));
            }
            if (handler.normalCount > targetArgs.length) {
                List<LocalCandidate> candidates = collectLocalCandidates(point, indexOf(point), false, false);
                List<LocalCandidate> locals = new ArrayList<>();
                for (LocalCandidate c : candidates) {
                    boolean isArg = false;
                    for (int slot : targetArgSlots) {
                        if (slot == c.slot()) { isArg = true; break; }
                    }
                    if (!isArg && !(c.slot() == 0 && !targetStatic)) locals.add(c);
                }
                locals.sort(java.util.Comparator.comparingInt(LocalCandidate::slot));
                int searchFrom = 0;
                List<ParamSpec> normalParams = new ArrayList<>();
                for (ParamSpec p : handler.params) if (p.kind == ParamKind.NORMAL) normalParams.add(p);
                for (int i = targetArgs.length; i < normalParams.size(); i++) {
                    ParamSpec p = normalParams.get(i);
                    boolean found = false;
                    for (int j = searchFrom; j < locals.size(); j++) {
                        LocalCandidate c = locals.get(j);
                        if (typeMatches(c.type(), p.type)) {
                            sources.add(new ValueSlot(p.type, c.slot()));
                            searchFrom = j + 1;
                            found = true;
                            break;
                        }
                    }
                    if (!found) {
                        int fallbackSlot = findFallbackLocalSlot(point, indexOf(point), p.type, locals);
                        if (fallbackSlot >= 0) {
                            sources.add(new ValueSlot(p.type, fallbackSlot));
                            found = true;
                        }
                    }
                    if (!found) {
                        throw new MixtiException(op.context + ": LocalCapture could not resolve local parameter "
                                + i + " of type " + p.type.getDescriptor());
                    }
                }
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
            IdentityHashMap<AbstractInsnNode, List<ConstantModification>> modifications = new IdentityHashMap<>();
            IdentityHashMap<AbstractInsnNode, InstanceofAction> instanceofActions = new IdentityHashMap<>();
            for (ResolvedOp op : ops) {
                if (op.spec.kind != MixinDefinition.Kind.MODIFY_CONSTANT) continue;
                SliceRange range = null;
                try {
                    if (op.spec.ats != null) {
                        for (MixinDefinition.AtSpec at : op.spec.ats) {
                            if (at.sliceSpec != null) {
                                range = sliceRange(at, op.context);
                                break;
                            }
                        }
                    }
                } catch (RuntimeException e) {
                    if (!lenient) throw e;
                    warnSkipped("Skipping @ModifyConstant in " + op.context + ": " + e.getMessage());
                    continue;
                }
                Map<MixinDefinition.ConstantSpec, Integer> counts = new IdentityHashMap<>();
                for (AbstractInsnNode node : original) {
                    if (!inSlice(range, node)) continue;
                    if (node instanceof TypeInsnNode ti && ti.getOpcode() == INSTANCEOF) {
                        for (MixinDefinition.ConstantSpec cs : op.spec.constants) {
                            if (!cs.hasClass || !ti.desc.equals(cs.classValue.getInternalName())) continue;
                            int count = counts.getOrDefault(cs, 0);
                            counts.put(cs, count + 1);
                            if (cs.ordinal >= 0 && count != cs.ordinal) continue;
                            if (!instanceofActions.containsKey(node)) {
                                instanceofActions.put(node, new InstanceofAction(op, cs));
                            }
                            break;
                        }
                        continue;
                    }
                    ConstantInfo ci = constantInfo(node);
                    if (ci == null) continue;
                    for (MixinDefinition.ConstantSpec cs : op.spec.constants) {
                        if (!constantMatches(cs, ci)) continue;
                        if (op.handler.normalCount != 1) {
                            throw new MixtiException(op.context + ": @ModifyConstant handler needs one constant parameter");
                        }
                        if (!firstNormalType(op.handler).equals(ci.type)) {
                            throw new MixtiException(op.context + ": @ModifyConstant type "
                                    + firstNormalType(op.handler).getDescriptor()
                                    + " does not match constant type " + ci.type.getDescriptor());
                        }
                        int count = counts.getOrDefault(cs, 0);
                        counts.put(cs, count + 1);
                        if (cs.ordinal >= 0 && count != cs.ordinal) continue;
                        modifications.computeIfAbsent(node, k -> new ArrayList<>())
                                .add(new ConstantModification(op, ci.type));
                        break;
                    }
                }
            }
            for (Map.Entry<AbstractInsnNode, List<ConstantModification>> entry : modifications.entrySet()) {
                AbstractInsnNode node = entry.getKey();
                ConstantInfo ci = constantInfo(node);
                if (ci == null) continue;
                Type type = ci.type;
                List<ConstantModification> actions = entry.getValue();
                int temp = alloc(type);
                InsnList code = new InsnList();
                ci.emit(code);
                AsmUtil.store(code, type, temp);
                for (int i = 0; i < actions.size(); i++) {
                    ConstantModification modification = actions.get(i);
                    emitHandlerCall(code, modification.op,
                            List.of(new ValueSlot(type, temp)), -1, null, null,
                            node, indexOf(node), null);
                    if (i + 1 < actions.size()) {
                        AsmUtil.store(code, type, temp);
                    }
                }
                method.instructions.insertBefore(node, code);
                method.instructions.remove(node);
            }
            for (Map.Entry<AbstractInsnNode, InstanceofAction> entry : instanceofActions.entrySet()) {
                emitInstanceOfConstant(entry.getValue().op,
                        (TypeInsnNode) entry.getKey(), entry.getValue().constant);
            }
        }

        private record ConstantModification(ResolvedOp op, Type type) {
        }

        private record InstanceofAction(ResolvedOp op, MixinDefinition.ConstantSpec constant) {
        }

        private void emitInstanceOfConstant(ResolvedOp op, TypeInsnNode node,
                                            MixinDefinition.ConstantSpec cs) {
            ResolvedHandler h = op.handler;
            if (h.normalCount != 2 || !h.returnType.equals(BOOLEAN_TYPE)
                    || !secondNormalType(h).equals(CLASS_TYPE)) {
                throw new MixtiException(op.context
                        + ": @ModifyConstant INSTANCEOF handler must be (Object, Class) -> boolean");
            }
            Type objType = firstNormalType(h);
            if (objType.getSort() != Type.OBJECT && objType.getSort() != Type.ARRAY) {
                throw new MixtiException(op.context + ": invalid INSTANCEOF handler first parameter " + objType);
            }
            InsnList code = new InsnList();
            int objSlot = alloc(objType);
            AsmUtil.store(code, OBJECT_TYPE, objSlot);
            int classSlot = alloc(CLASS_TYPE);
            code.add(new LdcInsnNode(Type.getObjectType(cs.classValue.getInternalName())));
            AsmUtil.store(code, CLASS_TYPE, classSlot);
            emitHandlerCall(code, op, List.of(new ValueSlot(objType, objSlot),
                    new ValueSlot(CLASS_TYPE, classSlot)), -1, null, null, node, indexOf(node), null);
            method.instructions.insertBefore(node, code);
            method.instructions.remove(node);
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
                Map<MethodInsnNode, List<InvocationAction>> local = new IdentityHashMap<>();
                try {
                    collectInvocationActions(op, local);
                } catch (RuntimeException e) {
                    if (!lenient) throw e;
                    warnSkipped("Skipping invocation injection in " + op.context + ": " + e.getMessage());
                    continue;
                }
                for (Map.Entry<MethodInsnNode, List<InvocationAction>> entry : local.entrySet()) {
                    actionsByNode.computeIfAbsent(entry.getKey(), k -> new ArrayList<>()).addAll(entry.getValue());
                }
            }
            for (AbstractInsnNode raw : original) {
                if (!(raw instanceof MethodInsnNode invoke)) continue;
                if (!method.instructions.contains(invoke)) continue;
                List<InvocationAction> actions = actionsByNode.get(invoke);
                if (actions == null || actions.isEmpty()) continue;
                try {
                    applyInvocationActions(invoke, actions);
                } catch (RuntimeException e) {
                    if (!lenient) throw e;
                    warnSkipped("Skipping invocation action in " + invoke.owner + "." + invoke.name
                            + invoke.desc + ": " + e.getMessage());
                }
            }
        }

        private void collectInvocationActions(ResolvedOp op, Map<MethodInsnNode, List<InvocationAction>> map) {
            MixinDefinition.InjectionSpec spec = op.spec;
            if (spec.kind == MixinDefinition.Kind.MODIFY_VARIABLE) return;
            for (MixinDefinition.AtSpec at : spec.ats) {
                if (!at.value.equals("INVOKE") && !at.value.equals("INVOKE_ASSIGN")) continue;
                InvokePattern pattern = parseInvokePattern(at, op.context);
                SliceRange range = sliceRange(at, op.context);
                int count = 0;
                int matched = 0;
                for (AbstractInsnNode raw : original) {
                    if (!(raw instanceof MethodInsnNode inv)) continue;
                    if (!pattern.matches(inv) || !inSlice(range, inv)) continue;
                    int cur = count++;
                    if (at.ordinal >= 0 && cur != at.ordinal) continue;
                    matched++;
                    List<InvocationAction> list = map.computeIfAbsent(inv, k -> new ArrayList<>());
                    list.add(new InvocationAction(op, at, pattern));
                }
                if (matched == 0) {
                    if (!spec.require) continue;
                    throw new MixtiException(op.context + ": @" + spec.kind + " injection point did not match any invocation of "
                            + pattern.owner + "." + pattern.name + pattern.desc);
                }
                if (at.ordinal >= 0 && matched == 0) {
                    if (!spec.require) continue;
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
            List<InvocationAction> assignInjects = new ArrayList<>();
            List<InvocationAction> primaries = new ArrayList<>();
            for (InvocationAction action : actions) {
                if (action.op.spec.kind == MixinDefinition.Kind.INJECT) {
                    if (action.at.value.equals("INVOKE_ASSIGN")) {
                        assignInjects.add(action);
                    } else if (action.at.shift.equals("AFTER")) {
                        afterInjects.add(action);
                    } else {
                        beforeInjects.add(action);
                    }
                } else {
                    primaries.add(action);
                }
            }
            InsnList replacement = new InsnList();
            if (primaries.isEmpty()) {
                replacement.add(copyInvoke(invoke));
            } else if (primaries.size() == 1) {
                emitPrimaryInvocationReplacement(replacement, invoke, primaries.get(0));
            } else {
                emitPrimaryChain(replacement, invoke, primaries);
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
                emitInvokeInject(code, action.op, invoke, null, indexOf(invoke));
                all.add(code);
            }
            if (spillBefore) {
                loadOperands(all, operandTypes, beforeSlots);
            }
            all.add(replacement);
            Type preservedAfter = invokeReturn.getSort() == Type.VOID ? null : invokeReturn;
            for (InvocationAction action : afterInjects) {
                InsnList code = new InsnList();
                emitInvokeInject(code, action.op, invoke, preservedAfter, indexOf(invoke));
                all.add(code);
            }
            method.instructions.insertBefore(invoke, all);
            method.instructions.remove(invoke);

            if (!assignInjects.isEmpty()) {
                AbstractInsnNode store = findStoreAfter(invoke, invokeReturn);
                int idx = indexOf(store) + 1;
                for (int i = assignInjects.size() - 1; i >= 0; i--) {
                    InvocationAction action = assignInjects.get(i);
                    InsnList code = new InsnList();
                    emitInvokeInject(code, action.op, store, null, idx);
                    method.instructions.insert(store, code);
                }
            }
        }

        private AbstractInsnNode findStoreAfter(MethodInsnNode invoke, Type returnType) {
            int start = original.indexOf(invoke);
            for (int i = start + 1; i < original.size(); i++) {
                AbstractInsnNode n = original.get(i);
                if (isPseudo(n)) continue;
                if (n instanceof TypeInsnNode t && t.getOpcode() == CHECKCAST) continue;
                int op = n.getOpcode();
                if (op >= ISTORE && op <= ASTORE) return n;
                if (op == PUTSTATIC || op == PUTFIELD || op == POP || op == POP2) return n;
                break;
            }
            throw new MixtiException("Could not locate assignment after INVOKE_ASSIGN target " + invoke.owner + "."
                    + invoke.name + invoke.desc);
        }

        private void emitInvokeInject(InsnList out, ResolvedOp op, AbstractInsnNode point,
                                      Type preservedStackType) {
            emitInvokeInject(out, op, point, preservedStackType, indexOf(point));
        }

        private void emitInvokeInject(InsnList out, ResolvedOp op, AbstractInsnNode point,
                                      Type preservedStackType, int pointIndex) {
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
            List<ValueSlot> normals = injectNormalSources(op, point);
            emitHandlerCall(out, op, normals, callbackSlot, null, null, point, pointIndex, null);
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

        private void emitPrimaryChain(InsnList out, MethodInsnNode invoke, List<InvocationAction> primaries) {
            Type invokeReturn = Type.getMethodType(invoke.desc).getReturnType();
            boolean invokeStatic = invoke.getOpcode() == INVOKESTATIC;
            List<Type> operandTypes = new ArrayList<>();
            if (!invokeStatic) operandTypes.add(Type.getObjectType(invoke.owner));
            Collections.addAll(operandTypes, Type.getMethodType(invoke.desc).getArgumentTypes());
            List<InvocationAction> conditions = new ArrayList<>();
            List<InvocationAction> modifies = new ArrayList<>();
            List<InvocationAction> wraps = new ArrayList<>();
            List<InvocationAction> others = new ArrayList<>();
            for (InvocationAction action : primaries) {
                switch (action.op.spec.kind) {
                    case WRAP_WITH_CONDITION -> conditions.add(action);
                    case MODIFY_EXPRESSION_VALUE -> modifies.add(action);
                    case WRAP_OPERATION -> wraps.add(action);
                    default -> others.add(action);
                }
            }
            if (conditions.isEmpty()) {
                emitCompositeCore(out, invoke, invokeReturn, invokeStatic, operandTypes,
                        wraps, others, modifies);
                return;
            }
            List<Integer> slots = spillOperands(out, operandTypes);
            emitConditional(out, invoke, invokeReturn, invokeStatic, operandTypes, slots,
                    conditions, 0, wraps, others, modifies);
        }

        private void emitConditional(InsnList out, MethodInsnNode invoke, Type invokeReturn,
                                     boolean invokeStatic, List<Type> operandTypes,
                                     List<Integer> operandSlots, List<InvocationAction> conditions,
                                     int index, List<InvocationAction> wraps,
                                     List<InvocationAction> others,
                                     List<InvocationAction> modifies) {
            InvocationAction condition = conditions.get(index);
            validateOperandParams(condition.op, operandTypes);
            List<ValueSlot> sources = new ArrayList<>();
            for (int i = 0; i < operandTypes.size(); i++) {
                sources.add(new ValueSlot(operandTypes.get(i), operandSlots.get(i)));
            }
            sources = appendCapturedTargetSources(condition.op, sources);
            emitHandlerCall(out, condition.op, sources, -1, null, null,
                    invoke, indexOf(invoke), null);
            LabelNode fail = new LabelNode();
            out.add(new JumpInsnNode(IFEQ, fail));
            loadOperands(out, operandTypes, operandSlots);
            if (index + 1 < conditions.size()) {
                emitConditional(out, invoke, invokeReturn, invokeStatic, operandTypes, operandSlots,
                        conditions, index + 1, wraps, others, modifies);
            } else {
                emitCompositeCore(out, invoke, invokeReturn, invokeStatic, operandTypes,
                        wraps, others, modifies);
            }
            if (invokeReturn.getSort() == Type.VOID) {
                out.add(fail);
            } else {
                LabelNode end = new LabelNode();
                out.add(new JumpInsnNode(GOTO, end));
                out.add(fail);
                AsmUtil.pushDefault(out, invokeReturn);
                out.add(end);
            }
        }

        private void emitCompositeCore(InsnList out, MethodInsnNode invoke, Type invokeReturn,
                                       boolean invokeStatic, List<Type> operandTypes,
                                       List<InvocationAction> wraps, List<InvocationAction> others,
                                       List<InvocationAction> modifies) {
            if (!others.isEmpty()) {
                if (others.size() == 1 && wraps.size() == 1
                        && others.get(0).op.spec.kind == MixinDefinition.Kind.REDIRECT) {
                    InvocationAction redirect = others.get(0);
                    ResolvedHandler rh = redirect.op.handler;
                    emitWrapOperationCustom(out, wraps.get(0).op, invoke, operandTypes, invokeStatic,
                            o -> {
                                if (targetStatic) {
                                    o.add(new InsnNode(ACONST_NULL));
                                } else {
                                    o.add(new VarInsnNode(ALOAD, 0));
                                }
                                o.add(new LdcInsnNode(Type.getObjectType(rh.helperInternal)));
                                o.add(new LdcInsnNode(rh.helperMethodName));
                                o.add(new LdcInsnNode(rh.helperMethodDesc));
                                AsmUtil.pushBoolean(o, rh.handlerInstance);
                                AsmUtil.invokeStatic(o, WRAP_SUPPORT, "fromHelper",
                                        "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;"
                                                + "Ljava/lang/String;Z)"
                                                + "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;");
                            });
                } else if (others.size() == 1 && wraps.isEmpty()) {
                    emitPrimaryInvocationReplacement(out, invoke, others.get(0));
                } else if (wraps.isEmpty() && allKind(others, MixinDefinition.Kind.MODIFY_ARG)) {
                    emitModifyArgChain(out, invoke, invokeStatic, operandTypes, others);
                } else {
                    StringBuilder detail = new StringBuilder();
                    for (InvocationAction action : others) {
                        if (detail.length() > 0) detail.append(", ");
                        detail.append(action.op.spec.kind).append(" @ ").append(action.op.context);
                    }
                    if (!wraps.isEmpty()) {
                        detail.append(" + wraps=").append(wraps.size());
                    }
                    throw new MixtiException(others.get(0).op.context
                            + ": unsupported combination of invocation operations: " + detail);
                }
            } else if (wraps.size() == 1) {
                emitWrapOperation(out, wraps.get(0).op, invoke, operandTypes, invokeStatic);
            } else if (wraps.size() > 1) {
                emitWrapChain(out, invoke, wraps);
            } else {
                out.add(copyInvoke(invoke));
            }
            for (InvocationAction modify : modifies) {
                if (invokeReturn.getSort() == Type.VOID) {
                    throw new MixtiException(modify.op.context
                            + ": @ModifyExpressionValue cannot target void expression");
                }
                emitModifyExpressionResult(out, modify.op, invokeReturn, invoke);
            }
        }

        private void emitModifyExpressionResult(InsnList out, ResolvedOp op, Type retType,
                                                MethodInsnNode invoke) {
            ResolvedHandler h = op.handler;
            Type p0 = firstNormalType(h);
            if (!p0.equals(retType) || !h.returnType.equals(retType)) {
                throw new MixtiException(op.context + ": @ModifyExpressionValue type mismatch: expected "
                        + retType + " but handler is " + p0 + " -> " + h.returnType);
            }
            int temp = alloc(retType);
            AsmUtil.store(out, retType, temp);
            validateCapturedTargetArgs(op, 1);
            List<ValueSlot> sources = appendCapturedTargetSources(op,
                    List.of(new ValueSlot(retType, temp)));
            emitHandlerCall(out, op, sources, -1, null, null, invoke, indexOf(invoke), null);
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
            if (h.normalCount < operandTypes.size()) {
                throw new MixtiException(op.context + ": @" + op.spec.kind + " handler takes "
                        + h.normalCount + " parameters but invocation has " + operandTypes.size() + " operands");
            }
            List<ParamSpec> normals = new ArrayList<>();
            for (ParamSpec p : h.params) {
                if (p.kind == ParamKind.NORMAL) normals.add(p);
            }
            for (int i = 0; i < operandTypes.size(); i++) {
                Type actual = operandTypes.get(i);
                Type expected = normals.get(i).type;
                if (!referenceCompatible(actual, expected) && !actual.equals(expected)) {
                    throw new MixtiException(op.context + ": handler parameter " + i + " type "
                            + expected.getDescriptor() + " does not match operand " + actual.getDescriptor());
                }
            }
            int captured = h.normalCount - operandTypes.size();
            if (captured > targetArgs.length) {
                throw new MixtiException(op.context + ": handler captures " + captured
                        + " target arguments but method only has " + targetArgs.length);
            }
            for (int i = 0; i < captured; i++) {
                Type actual = targetArgs[i];
                Type expected = normals.get(operandTypes.size() + i).type;
                if (!referenceCompatible(actual, expected) && !actual.equals(expected)) {
                    throw new MixtiException(op.context + ": captured target argument " + i + " type "
                            + expected.getDescriptor() + " does not match " + actual.getDescriptor());
                }
            }
        }

        private List<ValueSlot> appendCapturedTargetSources(ResolvedOp op, List<ValueSlot> base) {
            List<ValueSlot> result = new ArrayList<>(base);
            int captured = op.handler.normalCount - base.size();
            for (int i = 0; i < captured; i++) {
                result.add(new ValueSlot(targetArgs[i], targetArgSlots[i]));
            }
            return result;
        }

        private boolean referenceCompatible(Type actual, Type param) {
            boolean actualRef = actual.getSort() == Type.OBJECT || actual.getSort() == Type.ARRAY;
            boolean paramRef = param.getSort() == Type.OBJECT || param.getSort() == Type.ARRAY;
            return actualRef && paramRef;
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
            sources = appendCapturedTargetSources(op, sources);
            emitHandlerCall(out, op, sources, -1, null, null, invoke, indexOf(invoke), null);
        }

        private void emitWrapOperation(InsnList out, ResolvedOp op, MethodInsnNode invoke,
                                       List<Type> operandTypes, boolean invokeStatic) {
            emitWrapOperationCustom(out, op, invoke, operandTypes, invokeStatic, null);
        }

        private void emitWrapOperationCustom(InsnList out, ResolvedOp op, MethodInsnNode invoke,
                                             List<Type> operandTypes, boolean invokeStatic,
                                             OperationEmitter operationFactory) {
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
            sources = appendCapturedTargetSources(op, sources);
            int ciSlot = createCancellableCallback(out, op);
            OperationEmitter emitter = operationFactory != null ? operationFactory
                    : o -> emitCreateOperation(o, invoke, invokeStatic);
            emitHandlerCall(out, op, sources, ciSlot, null, emitter, invoke, indexOf(invoke), null);
            emitCancellableCheck(out, op, ciSlot, retType);
        }

        private void emitCreateOperation(InsnList out, MethodInsnNode invoke, boolean invokeStatic) {
            out.add(new LdcInsnNode(Type.getObjectType(invoke.owner)));
            out.add(new LdcInsnNode(invoke.name));
            out.add(new LdcInsnNode(invoke.desc));
            AsmUtil.pushBoolean(out, invokeStatic);
            AsmUtil.pushBoolean(out, invoke.getOpcode() == INVOKESPECIAL);
            out.add(new LdcInsnNode(targetType));
            AsmUtil.invokeStatic(out, WRAP_SUPPORT, "create",
                    "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;ZZLjava/lang/Class;)"
                            + "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;");
        }

        private int createCancellableCallback(InsnList out, ResolvedOp op) {
            if (op.handler.cancellableCount <= 0) return -1;
            if (op.handler.cancellableCount > 1) {
                throw new MixtiException(op.context + ": multiple @Cancellable callback parameters are not supported");
            }
            int ciSlot = alloc(OBJECT_TYPE);
            emitCreateCallback(out, op.handler.callbackKind(), true, targetReturn, false, -1, true);
            out.add(new VarInsnNode(ASTORE, ciSlot));
            return ciSlot;
        }

        private void emitCancellableCheck(InsnList out, ResolvedOp op, int ciSlot, Type operationResultType) {
            if (ciSlot < 0) return;
            LabelNode cont = new LabelNode();
            out.add(new VarInsnNode(ALOAD, ciSlot));
            AsmUtil.invokeVirtual(out, callbackOwningClass(op.handler.callbackKind()), "isCancelled", "()Z");
            out.add(new JumpInsnNode(IFEQ, cont));
            if (operationResultType != null && operationResultType.getSort() != Type.VOID) {
                out.add(new InsnNode(operationResultType.getSize() == 2 ? POP2 : POP));
            }
            if (targetReturn.getSort() == Type.VOID) {
                out.add(new InsnNode(RETURN));
            } else {
                out.add(new VarInsnNode(ALOAD, ciSlot));
                AsmUtil.invokeVirtual(out, callbackReturningClass(op.handler.callbackKind()),
                        "getReturnValue", "()Ljava/lang/Object;");
                AsmUtil.unbox(out, targetReturn);
                out.add(new InsnNode(AsmUtil.returnOpcode(targetReturn)));
            }
            out.add(cont);
        }

        private void emitWrapChain(InsnList out, MethodInsnNode invoke, List<InvocationAction> wraps) {
            boolean invokeStatic = invoke.getOpcode() == INVOKESTATIC;
            Type methodType = Type.getMethodType(invoke.desc);
            Type[] args = methodType.getArgumentTypes();
            Type retType = methodType.getReturnType();
            List<Type> operandTypes = new ArrayList<>();
            if (!invokeStatic) operandTypes.add(Type.getObjectType(invoke.owner));
            Collections.addAll(operandTypes, args);
            for (InvocationAction wrap : wraps) {
                validateOperandParams(wrap.op, operandTypes);
                if (!wrap.op.handler.returnType.equals(retType)) {
                    throw new MixtiException(wrap.op.context + ": @WrapOperation return type mismatch");
                }
            }
            for (int i = 1; i < wraps.size(); i++) {
                for (ParamSpec p : wraps.get(i).op.handler.params) {
                    if (p.kind == ParamKind.SHARE) {
                        throw new MixtiException(wraps.get(i).op.context
                                + ": chained @WrapOperation with @Share is not supported");
                    }
                    if (p.kind != ParamKind.LOCAL && p.kind != ParamKind.NORMAL
                            && p.kind != ParamKind.OPERATION) {
                        throw new MixtiException(wraps.get(i).op.context
                                + ": chained @WrapOperation with callback parameters is not supported");
                    }
                    if (p.kind == ParamKind.NORMAL && p.normalIndex >= operandTypes.size()) {
                        throw new MixtiException(wraps.get(i).op.context
                                + ": chained @WrapOperation with captured target arguments is not supported");
                    }
                }
            }
            List<Integer> slots = spillOperands(out, operandTypes);
            List<ValueSlot> sources = new ArrayList<>();
            for (int i = 0; i < operandTypes.size(); i++) {
                sources.add(new ValueSlot(operandTypes.get(i), slots.get(i)));
            }
            sources = appendCapturedTargetSources(wraps.get(0).op, sources);
            List<InvocationAction> inner = wraps.subList(1, wraps.size());
            int ciSlot = createCancellableCallback(out, wraps.get(0).op);
            emitHandlerCall(out, wraps.get(0).op, sources, ciSlot, null,
                    o -> emitChainOperation(o, invoke, inner, invokeStatic),
                    invoke, indexOf(invoke), null);
            emitCancellableCheck(out, wraps.get(0).op, ciSlot, retType);
        }

        private void emitChainOperation(InsnList out, MethodInsnNode invoke,
                                        List<InvocationAction> inner, boolean invokeStatic) {
            int pointIndex = indexOf(invoke);
            Type operationType = Type.getObjectType(OPERATION);
            int opSlot = alloc(operationType);
            emitCreateOperation(out, invoke, invokeStatic);
            out.add(new VarInsnNode(ASTORE, opSlot));
            int operandCount = Type.getArgumentTypes(invoke.desc).length + (invokeStatic ? 0 : 1);
            for (int i = inner.size() - 1; i >= 0; i--) {
                ResolvedOp innerOp = inner.get(i).op;
                ResolvedHandler h = innerOp.handler;
                List<Integer> layout = new ArrayList<>();
                List<ParamSpec> localParams = new ArrayList<>();
                if (h.handlerInstance) {
                    layout.add(-1);
                }
                for (ParamSpec p : h.params) {
                    switch (p.kind) {
                        case NORMAL -> {
                            if (p.normalIndex >= operandCount) {
                                throw new MixtiException(innerOp.context
                                        + ": chained @WrapOperation with captured target arguments is not supported");
                            }
                            layout.add(p.normalIndex);
                        }
                        case OPERATION -> layout.add(-2);
                        case LOCAL -> {
                            if (p.local == null || isSugarRefType(p.type)) {
                                throw new MixtiException(innerOp.context
                                        + ": chained @WrapOperation with this @Local type is not supported");
                            }
                            layout.add(-100 - localParams.size());
                            localParams.add(p);
                        }
                        default -> throw new MixtiException(innerOp.context
                                + ": chained @WrapOperation with unsupported handler parameter");
                    }
                }
                out.add(new VarInsnNode(ALOAD, opSlot));
                if (h.handlerInstance) {
                    out.add(new VarInsnNode(ALOAD, 0));
                } else {
                    out.add(new InsnNode(ACONST_NULL));
                }
                out.add(new LdcInsnNode(Type.getObjectType(h.helperInternal)));
                out.add(new LdcInsnNode(h.helperMethodName));
                out.add(new LdcInsnNode(h.helperMethodDesc));
                AsmUtil.pushInt(out, layout.size());
                out.add(new IntInsnNode(NEWARRAY, T_INT));
                for (int j = 0; j < layout.size(); j++) {
                    out.add(new InsnNode(DUP));
                    AsmUtil.pushInt(out, j);
                    AsmUtil.pushInt(out, layout.get(j));
                    out.add(new InsnNode(IASTORE));
                }
                AsmUtil.pushInt(out, localParams.size());
                out.add(new TypeInsnNode(ANEWARRAY, AsmUtil.OBJECT));
                for (int j = 0; j < localParams.size(); j++) {
                    ParamSpec p = localParams.get(j);
                    Type targetType = p.localTargetType != null ? p.localTargetType : p.type;
                    int slot = resolveLocal(innerOp, p.local, targetType, invoke, pointIndex);
                    out.add(new InsnNode(DUP));
                    AsmUtil.pushInt(out, j);
                    AsmUtil.load(out, targetType, slot);
                    AsmUtil.box(out, targetType);
                    out.add(new InsnNode(AASTORE));
                }
                AsmUtil.invokeStatic(out, WRAP_SUPPORT, "chainWithPlan",
                        "(Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;"
                                + "Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/String;"
                                + "Ljava/lang/String;[I[Ljava/lang/Object;)"
                                + "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;");
                out.add(new VarInsnNode(ASTORE, opSlot));
            }
            out.add(new VarInsnNode(ALOAD, opSlot));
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
            sources = appendCapturedTargetSources(op, sources);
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
            out.add(copyInvoke(invoke));
            emitModifyExpressionResult(out, op, retType, invoke);
        }

        private void validateCapturedTargetArgs(ResolvedOp op, int baseNormalCount) {
            int captured = op.handler.normalCount - baseNormalCount;
            if (captured < 0) {
                throw new MixtiException(op.context + ": handler takes too few parameters");
            }
            if (captured > targetArgs.length) {
                throw new MixtiException(op.context + ": handler captures " + captured
                        + " target arguments but method only has " + targetArgs.length);
            }
            List<ParamSpec> normals = new ArrayList<>();
            for (ParamSpec p : op.handler.params) {
                if (p.kind == ParamKind.NORMAL) normals.add(p);
            }
            for (int i = 0; i < captured; i++) {
                Type actual = targetArgs[i];
                Type expected = normals.get(baseNormalCount + i).type;
                if (!referenceCompatible(actual, expected) && !actual.equals(expected)) {
                    throw new MixtiException(op.context + ": captured target argument " + i + " type "
                            + expected.getDescriptor() + " does not match " + actual.getDescriptor());
                }
            }
        }

        private void emitModifyReceiver(InsnList out, ResolvedOp op, MethodInsnNode invoke,
                                        List<Type> operandTypes, boolean invokeStatic) {
            if (invokeStatic) {
                throw new MixtiException(op.context + ": @ModifyReceiver requires a non-static invocation");
            }
            ResolvedHandler h = op.handler;
            Type receiverType = operandTypes.get(0);
            Type p0 = firstNormalType(h);
            if (h.normalCount < 1) {
                throw new MixtiException(op.context + ": @ModifyReceiver handler needs one param");
            }
            validateCapturedTargetArgs(op, 1);
            List<Integer> slots = spillOperands(out, operandTypes);
            List<ValueSlot> sources = appendCapturedTargetSources(op,
                    List.of(new ValueSlot(receiverType, slots.get(0))));
            emitHandlerCall(out, op, sources, -1, null, null,
                    invoke, indexOf(invoke), null);
            AsmUtil.store(out, h.returnType, slots.get(0));
            // load replaced receiver using handler return type then rest args
            AsmUtil.load(out, h.returnType, slots.get(0));
            for (int i = 1; i < operandTypes.size(); i++) {
                AsmUtil.load(out, operandTypes.get(i), slots.get(i));
            }
            out.add(copyInvoke(invoke));
        }

        private boolean allKind(List<InvocationAction> actions, MixinDefinition.Kind kind) {
            for (InvocationAction action : actions) {
                if (action.op.spec.kind != kind) return false;
            }
            return true;
        }

        private void emitModifyArgChain(InsnList out, MethodInsnNode invoke, boolean invokeStatic,
                                        List<Type> operandTypes, List<InvocationAction> actions) {
            Type[] args = Type.getMethodType(invoke.desc).getArgumentTypes();
            List<Integer> slots = spillOperands(out, operandTypes);
            int firstArgOperand = invokeStatic ? 0 : 1;
            for (InvocationAction action : actions) {
                ResolvedOp op = action.op;
                ResolvedHandler h = op.handler;
                if (h.normalCount != 1) {
                    throw new MixtiException(op.context
                            + ": chained @ModifyArg requires a single argument parameter");
                }
                int argIndex = op.spec.index;
                Type paramType = firstNormalType(h);
                if (argIndex < 0) {
                    for (int i = 0; i < args.length; i++) {
                        if (args[i].equals(paramType)) {
                            argIndex = i;
                            break;
                        }
                    }
                }
                if (argIndex < 0 || argIndex >= args.length) {
                    throw new MixtiException(op.context + ": @ModifyArg index " + argIndex + " out of range");
                }
                if (!args[argIndex].equals(paramType) || !h.returnType.equals(paramType)) {
                    throw new MixtiException(op.context + ": @ModifyArg type mismatch at index " + argIndex);
                }
                validateCapturedTargetArgs(op, 1);
                List<ValueSlot> sources = appendCapturedTargetSources(op,
                        List.of(new ValueSlot(paramType, slots.get(firstArgOperand + argIndex))));
                emitHandlerCall(out, op, sources, -1, null, null, invoke, indexOf(invoke), null);
                AsmUtil.store(out, h.returnType, slots.get(firstArgOperand + argIndex));
            }
            loadOperands(out, operandTypes, slots);
            out.add(copyInvoke(invoke));
        }

        private void emitModifyArg(InsnList out, ResolvedOp op, MethodInsnNode invoke,
                                   Type[] args, boolean invokeStatic) {
            ResolvedHandler h = op.handler;
            int argIndex = op.spec.index;
            Type targetArgType;
            if (h.normalCount == 1) {
                targetArgType = firstNormalType(h);
                if (!h.returnType.equals(targetArgType)) {
                    throw new MixtiException(op.context + ": @ModifyArg return type mismatch");
                }
                if (argIndex < 0) {
                    for (int i = 0; i < args.length; i++) {
                        if (args[i].equals(targetArgType)) { argIndex = i; break; }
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
            } else {
                if (argIndex < 0 || argIndex >= args.length) {
                    throw new MixtiException(op.context + ": @ModifyArg index " + argIndex + " out of range");
                }
                targetArgType = args[argIndex];
                if (!h.returnType.equals(targetArgType)) {
                    throw new MixtiException(op.context + ": @ModifyArg return type mismatch");
                }
            }
            List<Type> operandTypes = new ArrayList<>();
            if (!invokeStatic) operandTypes.add(Type.getObjectType(invoke.owner));
            Collections.addAll(operandTypes, args);
            List<Integer> slots = spillOperands(out, operandTypes);
            int firstArgOperand = invokeStatic ? 0 : 1;
            int operandIndex = firstArgOperand + argIndex;
            List<ValueSlot> sources = new ArrayList<>();
            if (h.normalCount == 1) {
                sources.add(new ValueSlot(targetArgType, slots.get(operandIndex)));
            } else {
                List<ParamSpec> normals = new ArrayList<>();
                for (ParamSpec p : h.params) if (p.kind == ParamKind.NORMAL) normals.add(p);
                if (normals.size() > args.length) {
                    throw new MixtiException(op.context + ": @ModifyArg handler takes too many parameters");
                }
                for (int i = 0; i < normals.size(); i++) {
                    Type expected = normals.get(i).type;
                    int matched = -1;
                    for (int j = i; j < args.length; j++) {
                        if (args[j].equals(expected)) { matched = j; break; }
                    }
                    if (matched < 0) {
                        throw new MixtiException(op.context + ": @ModifyArg handler parameter " + i
                                + " does not match target arguments");
                    }
                    sources.add(new ValueSlot(expected, slots.get(firstArgOperand + matched)));
                }
            }
            emitHandlerCall(out, op, sources, -1, null, null, invoke, indexOf(invoke), null);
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
            validateCapturedTargetArgs(op, 1);
            List<ValueSlot> modifyArgsSources = appendCapturedTargetSources(op,
                    List.of(new ValueSlot(Type.getObjectType(ARGS_TYPE), argsObjSlot)));
            emitHandlerCall(out, op, modifyArgsSources,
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
            List<LocalRestore> localRestores = new ArrayList<>();
            for (ParamSpec p : handler.params) {
                switch (p.kind) {
                    case NORMAL -> {
                        ValueSlot src = normalSources.get(p.normalIndex);
                        AsmUtil.load(out, p.type, src.slot);
                    }
                    case CALLBACK, CANCELLABLE -> out.add(new VarInsnNode(ALOAD, callbackSlot));
                    case OPERATION -> {
                        if (operationEmitter == null) {
                            throw new MixtiException(op.context + ": missing Operation emitter");
                        }
                        operationEmitter.emit(out);
                    }
                    case LOCAL -> {
                        Type targetType = p.localTargetType != null ? p.localTargetType : p.type;
                        int slot = resolveLocal(op, p.local, targetType, point, pointIndex);
                        if (isSugarRefType(p.type)) {
                            String refInternal = refInternalName(p.type);
                            Type valueType = refValueType(p.type, targetType);
                            Type refType = Type.getObjectType(refInternal);
                            int refSlot = alloc(refType);
                            out.add(new TypeInsnNode(NEW, refInternal));
                            out.add(new InsnNode(DUP));
                            AsmUtil.load(out, targetType, slot);
                            out.add(new MethodInsnNode(INVOKESPECIAL, refInternal, "<init>",
                                    Type.getMethodDescriptor(VOID_TYPE, valueType), false));
                            out.add(new VarInsnNode(ASTORE, refSlot));
                            out.add(new VarInsnNode(ALOAD, refSlot));
                            localRestores.add(new LocalRestore(refInternal, refSlot, targetType, valueType, slot));
                        } else {
                            AsmUtil.load(out, targetType, slot);
                        }
                    }
                    case SHARE -> {
                        String key = shareKey(op, p.share);
                        ShareSlot share = shares.get(key);
                        Type underlying = share.type();
                        String refInternal = refInternalName(p.type);
                        Type valueType = refValueType(p.type, underlying);
                        Type refType = Type.getObjectType(refInternal);
                        int refSlot = alloc(refType);
                        out.add(new TypeInsnNode(NEW, refInternal));
                        out.add(new InsnNode(DUP));
                        AsmUtil.load(out, underlying, share.slot());
                        out.add(new MethodInsnNode(INVOKESPECIAL, refInternal, "<init>",
                                Type.getMethodDescriptor(VOID_TYPE, valueType), false));
                        out.add(new VarInsnNode(ASTORE, refSlot));
                        out.add(new VarInsnNode(ALOAD, refSlot));
                        restores.add(new ShareRestore(refInternal, refSlot, underlying, valueType, share.slot()));
                    }
                }
            }
            AsmUtil.invokeStatic(out, handler.helperInternal, handler.helperMethodName, handler.helperMethodDesc);
            for (ShareRestore r : restores) {
                out.add(new VarInsnNode(ALOAD, r.refSlot));
                out.add(new MethodInsnNode(INVOKEVIRTUAL, r.refInternal, "get",
                        Type.getMethodDescriptor(r.valueType), false));
                if (!r.valueType.equals(r.underlying)) AsmUtil.unbox(out, r.underlying);
                AsmUtil.store(out, r.underlying, r.shareSlot);
            }
            for (LocalRestore r : localRestores) {
                out.add(new VarInsnNode(ALOAD, r.refSlot));
                out.add(new MethodInsnNode(INVOKEVIRTUAL, r.refInternal, "get",
                        Type.getMethodDescriptor(r.valueType), false));
                if (!r.valueType.equals(r.targetType)) AsmUtil.unbox(out, r.targetType);
                AsmUtil.store(out, r.targetType, r.localSlot);
            }
        }

        private record ShareRestore(String refInternal, int refSlot, Type underlying, Type valueType, int shareSlot) {
        }

        private record LocalRestore(String refInternal, int refSlot, Type targetType, Type valueType, int localSlot) {
        }

        private Type refValueType(Type refType, Type underlying) {
            return "com/llamalad7/mixinextras/sugar/ref/LocalRef".equals(refType.getInternalName())
                    ? OBJECT_TYPE : underlying;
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
                    out.add(new TypeInsnNode(NEW, OUR_CI));
                    out.add(new InsnNode(DUP));
                    AsmUtil.pushBoolean(out, cancellable);
                    out.add(new MethodInsnNode(INVOKESPECIAL, OUR_CI, "<init>", "(Z)V", false));
                }
                case SPONGE_RET -> {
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
            }
        }

        private String callbackOwningClass(CallbackKind kind) {
            return switch (kind) {
                case OUR_VOID, SPONGE_VOID -> OUR_CI;
                case OUR_RET, SPONGE_RET -> OUR_CIR;
            };
        }

        private String callbackReturningClass(CallbackKind kind) {
            return switch (kind) {
                case OUR_RET, SPONGE_RET -> OUR_CIR;
                case OUR_VOID, SPONGE_VOID -> OUR_CI;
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

        private int findFallbackLocalSlot(AbstractInsnNode point, int pointIndex, Type expected,
                                          List<LocalCandidate> knownLocals) {
            if (pointIndex < 0) pointIndex = 0;
            // First check the local variable table (scope check may have missed because
            // of a stripped scope or a mismatched label index).
            if (method.localVariables != null) {
                for (LocalVariableNode lv : method.localVariables) {
                    if (lv.index == 0 && !targetStatic) continue;
                    if (isArgSlot(lv.index)) continue;
                    if (typeMatches(Type.getType(lv.desc), expected)) {
                        return lv.index;
                    }
                }
            }
            // Fall back to scanning backwards for the nearest compatible load/store.
            for (int i = Math.min(pointIndex, original.size() - 1); i >= 0; i--) {
                AbstractInsnNode n = original.get(i);
                if (!(n instanceof VarInsnNode v)) continue;
                int op = v.getOpcode();
                if (v.var == 0 && !targetStatic) continue;
                if (isArgSlot(v.var)) continue;
                if (expected.getSort() == Type.OBJECT || expected.getSort() == Type.ARRAY) {
                    if (op != ALOAD && op != ASTORE) continue;
                    Type lvType = findLocalTypeBySlot(v.var);
                    if (lvType != null && !typeMatches(lvType, expected)) continue;
                    boolean candidateSeen = false;
                    for (LocalCandidate c : knownLocals) {
                        if (c.slot() == v.var) {
                            if (typeMatches(c.type(), expected)) return v.var;
                            candidateSeen = true;
                            break;
                        }
                    }
                    if (!candidateSeen) return v.var;
                } else {
                    Type candidateType = stackTypeForVarOpcode(op);
                    if (candidateType != null && typeMatches(candidateType, expected)) {
                        return v.var;
                    }
                }
            }
            return -1;
        }

        private boolean isArgSlot(int slot) {
            for (int s : targetArgSlots) {
                if (s == slot) return true;
            }
            return false;
        }

        private Type findLocalTypeBySlot(int slot) {
            if (method.localVariables != null) {
                for (LocalVariableNode lv : method.localVariables) {
                    if (lv.index == slot) return Type.getType(lv.desc);
                }
            }
            return null;
        }

        private Type stackTypeForVarOpcode(int opcode) {
            return switch (opcode) {
                case ILOAD, ISTORE -> Type.INT_TYPE;
                case LLOAD, LSTORE -> Type.LONG_TYPE;
                case FLOAD, FSTORE -> Type.FLOAT_TYPE;
                case DLOAD, DSTORE -> Type.DOUBLE_TYPE;
                case ALOAD, ASTORE -> OBJECT_TYPE;
                default -> null;
            };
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
            if (!argsOnly) {
                java.util.Set<Integer> knownSlots = new LinkedHashSet<>();
                if (!targetStatic) knownSlots.add(0);
                for (int s : targetArgSlots) knownSlots.add(s);
                if (method.localVariables != null) {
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
                        knownSlots.add(lv.index);
                    }
                }
                if (frames != null && idx < frames.length) {
                    Frame<BasicValue> frame = frames[Math.max(0, Math.min(idx, frames.length - 1))];
                    if (frame != null) {
                        for (int slot = 0; slot < frame.getLocals(); slot++) {
                            if (knownSlots.contains(slot)) continue;
                            Type type = frameLocalType(slot, idx);
                            if (type == null) continue;
                            list.add(new LocalCandidate(slot, type, "slot" + slot, -1, Integer.MAX_VALUE));
                            knownSlots.add(slot);
                        }
                    }
                }
            }
            return list;
        }
    }
}
