package io.mikaple.mixti;

import io.mikaple.mixti.agent.AttachHelper;
import io.mikaple.mixti.agent.MixtiAgent;
import io.mikaple.mixti.internal.HelperGenerator;
import io.mikaple.mixti.internal.MixinDefinition;
import io.mikaple.mixti.internal.MixinParser;
import io.mikaple.mixti.internal.MixinPlan;
import io.mikaple.mixti.internal.TargetTransformer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/**
 * Public entry point of the Mixti runtime.
 *
 * <p>Call {@link #register(Class)} once per {@code @Mixti} class. The runtime
 * dynamically attaches a Java agent to the current JVM (or reuses one that was
 * started with {@code -javaagent:mixti.jar}) and registers a retransforming
 * {@link ClassFileTransformer}. Target classes are transformed whether they
 * are loaded later or have already been loaded.</p>
 */
public final class MixtiRuntime {
    public static final String DEFAULT_OWNER = "default";
    private static final Object LOCK = new Object();
    private static final Map<String, CopyOnWriteArrayList<MixinPlan>> PLANS = new ConcurrentHashMap<>();
    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final java.util.Set<String> REGISTERED_MIXINS = ConcurrentHashMap.newKeySet();
    private static final Map<String, Throwable> TRANSFORM_ERRORS = new ConcurrentHashMap<>();
    private static final java.util.Set<String> SCHEMA_LOADED_CLASSES = ConcurrentHashMap.newKeySet();
    private static final Map<String, java.util.Set<String>> SCHEMA_OWNERS = new ConcurrentHashMap<>();
    private static final Map<String, TargetTransformer.RetainedSchema> RETAINED_SCHEMA = new ConcurrentHashMap<>();
    private static final Map<String, Class<?>> HELPERS = new ConcurrentHashMap<>();
    private static final Map<String, java.util.Set<String>> OWNER_MIXINS = new ConcurrentHashMap<>();

    private static volatile Instrumentation instrumentation;
    private static volatile boolean transformerRegistered;
    private static Path cachedAgentJar;

    private MixtiRuntime() {
    }

    /** Registers a mixin class and applies it immediately to loaded targets. */
    public static void register(Class<?> mixinClass) {
        register(mixinClass, DEFAULT_OWNER);
    }

    /** Registers a mixin class under an owner group so it can be removed later. */
    public static void register(Class<?> mixinClass, String owner) {
        if (mixinClass == null) {
            throw new IllegalArgumentException("mixinClass == null");
        }
        String internalName = mixinClass.getName().replace('.', '/');
        byte[] bytes = readClassBytes(mixinClass.getClassLoader(), internalName);
        registerParsed(mixinClass, mixinClass.getClassLoader(), internalName, bytes, normalizeOwner(owner));
    }

    /**
     * Registers a mixin by name through a class loader. Target classes are not
     * loaded by this call.
     */
    public static void register(ClassLoader loader, String mixinClassName) {
        register(loader, mixinClassName, DEFAULT_OWNER);
    }

    /** Registers a mixin by name under an owner group. */
    public static void register(ClassLoader loader, String mixinClassName, String owner) {
        if (loader == null) {
            throw new IllegalArgumentException("loader == null");
        }
        if (mixinClassName == null) {
            throw new IllegalArgumentException("mixinClassName == null");
        }
        String internalName = mixinClassName.replace('.', '/');
        byte[] bytes = readClassBytes(loader, internalName);
        // Parse from bytes without loading the mixin class: Sponge-style mixin
        // classes often extend their target, and loading them here would load
        // the target before its mixin plan exists.
        registerParsed(null, loader, internalName, bytes, normalizeOwner(owner));
    }

    /** Registers several mixins in order. */
    public static void registerAll(Class<?>... mixinClasses) {
        for (Class<?> mixinClass : mixinClasses) {
            register(mixinClass);
        }
    }

    /**
     * Schema members added to loaded classes are retained as forwarding stubs when
     * an owner unloads (the JVM forbids deleting methods/interfaces), so every
     * owner can be unregistered at runtime.
     */
    public static boolean canUnregisterOwner(String owner) {
        return true;
    }

    /** Returns whether any loaded target class still carries schema members from this owner. */
    public static boolean hasSchemaMembersForOwner(String owner) {
        String normalizedOwner = normalizeOwner(owner);
        for (java.util.Set<String> owners : SCHEMA_OWNERS.values()) {
            if (owners.contains(normalizedOwner)) {
                return true;
            }
        }
        return false;
    }

    public static void checkUnregisterOwner(String owner) {
    }

    /**
     * Removes all mixins belonging to an owner and retransforms every affected
     * loaded target class from its original bytes. Returns the number of plans removed.
     */
    public static int unregisterOwner(String owner) {
        String normalizedOwner = normalizeOwner(owner);
        checkUnregisterOwner(normalizedOwner);
        List<MixinPlan> removed = new ArrayList<>();
        java.util.Set<String> targets = new java.util.LinkedHashSet<>();
        for (String targetInternalName : new ArrayList<>(PLANS.keySet())) {
            CopyOnWriteArrayList<MixinPlan> plans = PLANS.get(targetInternalName);
            if (plans == null) {
                continue;
            }
            boolean removedAny = false;
            for (MixinPlan plan : new ArrayList<>(plans)) {
                if (normalizedOwner.equals(plan.owner()) && plans.remove(plan)) {
                    removed.add(plan);
                    removedAny = true;
                }
            }
            if (removedAny) {
                targets.add(targetInternalName);
            }
            if (plans.isEmpty()) {
                PLANS.remove(targetInternalName, plans);
            }
        }
        if (removed.isEmpty()) {
            OWNER_MIXINS.remove(normalizedOwner);
            return 0;
        }
        Map<String, Class<?>> removedHelpers = new ConcurrentHashMap<>();
        for (MixinPlan plan : removed) {
            String helperBinary = binary(plan.helperInternalName());
            Class<?> helper = HELPERS.remove(helperBinary);
            if (helper != null) {
                removedHelpers.put(helperBinary, helper);
            }
            REGISTERED_MIXINS.remove(normalizedOwner + '\0' + plan.definition().mixinInternalName);
        }
        OWNER_MIXINS.remove(normalizedOwner);
        List<String> retransformed = new ArrayList<>();
        try {
            if (!targets.isEmpty()) {
                Instrumentation inst = ensureInstrumentation();
                for (String targetInternalName : targets) {
                    retransformLoaded(inst, targetInternalName);
                    retransformed.add(targetInternalName);
                }
            }
        } catch (RuntimeException | Error failure) {
            // Roll back the plan/helper/registration mutations and ask the JVM
            // to re-apply the previous target bytecode so a failed unload never
            // leaves loaded classes pointing at missing helper methods.
            for (MixinPlan plan : removed) {
                PLANS.computeIfAbsent(plan.targetInternalName(), k -> new CopyOnWriteArrayList<>()).add(plan);
            }
            HELPERS.putAll(removedHelpers);
            for (MixinPlan plan : removed) {
                REGISTERED_MIXINS.add(normalizedOwner + '\0' + plan.definition().mixinInternalName);
            }
            OWNER_MIXINS.computeIfAbsent(normalizedOwner, k -> ConcurrentHashMap.newKeySet())
                    .addAll(removed.stream().map(p -> p.definition().mixinInternalName).toList());
            try {
                Instrumentation inst = ensureInstrumentation();
                for (String targetInternalName : retransformed) {
                    retransformLoaded(inst, targetInternalName);
                }
            } catch (Throwable rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw failure;
        }
        return removed.size();
    }

    /**
     * Returns a helper class generated by Mixti, or {@code null}. Custom class
     * loaders use this so game classes can resolve helper classes defined in a
     * mod's isolated class loader without making that loader the game loader.
     */
    public static Class<?> findDefinedClass(String className) {
        if (className == null) {
            return null;
        }
        Class<?> helper = HELPERS.get(className);
        if (helper != null) {
            return helper;
        }
        if (className.indexOf('/') >= 0) {
            return HELPERS.get(className.replace('/', '.'));
        }
        return null;
    }

    /** Attaches the agent and installs the transformer ahead of time. */
    public static void bootstrap() {
        ensureInstrumentation();
    }

    public static boolean isInstrumented() {
        return instrumentation != null || System.getProperties().get(MixtiAgent.INSTRUMENTATION_KEY) != null;
    }

    /** Called reflectively by {@link MixtiAgent}; may also be called by launchers. */
    public static void installInstrumentation(Instrumentation inst) {
        if (inst == null) {
            throw new IllegalArgumentException("inst == null");
        }
        synchronized (LOCK) {
            if (instrumentation == null) {
                instrumentation = inst;
            }
            if (!transformerRegistered) {
                inst.addTransformer(new Transformer(), true);
                transformerRegistered = true;
            }
        }
    }

    private static String normalizeOwner(String owner) {
        return owner == null || owner.isEmpty() ? DEFAULT_OWNER : owner;
    }

    /**
     * Enables or disables lenient target transformation. Launchers that load
     * arbitrary third-party mod binaries enable this so one unsupported mixin
     * injection cannot prevent the entire target class from being transformed.
     */
    public static void setLenient(boolean lenient) {
        TargetTransformer.setLenient(lenient);
    }

    /** Returns the target internal name for a registered mixin, or null. */
    public static String findTargetForMixin(String mixinInternalName) {
        if (mixinInternalName == null) {
            return null;
        }
        String wanted = mixinInternalName.replace('.', '/');
        for (CopyOnWriteArrayList<MixinPlan> plans : PLANS.values()) {
            for (MixinPlan plan : plans) {
                if (wanted.equals(plan.definition().mixinInternalName)) {
                    return plan.targetInternalName();
                }
            }
        }
        return null;
    }

    /** Returns the generated helper internal name for a mixin applied to a target, or null. */
    public static String findHelperForMixin(String mixinInternalName, String targetInternalName) {
        if (mixinInternalName == null) {
            return null;
        }
        String wanted = mixinInternalName.replace('.', '/');
        for (Map.Entry<String, CopyOnWriteArrayList<MixinPlan>> entry : PLANS.entrySet()) {
            if (targetInternalName != null && !targetInternalName.equals(entry.getKey())) {
                continue;
            }
            for (MixinPlan plan : entry.getValue()) {
                if (wanted.equals(plan.definition().mixinInternalName)) {
                    return plan.helperInternalName();
                }
            }
        }
        return null;
    }

    private static void registerParsed(Class<?> mixinClass, ClassLoader loader, String internalName,
                                       byte[] bytes, String owner) {
        String registeredKey = owner + '\0' + internalName;
        if (!REGISTERED_MIXINS.add(registeredKey)) {
            return;
        }
        List<MixinPlan> addedPlans = new ArrayList<>();
        List<String> addedHelpers = new ArrayList<>();
        try {
            Instrumentation inst = ensureInstrumentation();
            MixinDefinition def = MixinParser.parse(internalName, bytes);
            for (String targetInternalName : def.targets) {
                long sequence = SEQUENCE.incrementAndGet();
                String helperInternalName = def.mixinInternalName + "$Mixti$" + sequence;
                byte[] helperBytes;
                try {
                    helperBytes = HelperGenerator.generate(def, targetInternalName, helperInternalName, loader);
                } catch (RuntimeException e) {
                    throw new MixtiException("Failed to generate helper for "
                            + DescriptorsUtil.binary(def.mixinInternalName) + " -> "
                            + DescriptorsUtil.binary(targetInternalName), e);
                }
                try {
                    Class<?> helperClass = tryDefineHelper(loader, helperInternalName, helperBytes);
                    if (helperClass == null) {
                        Class<?> definitionClass = mixinClass;
                        if (definitionClass == null) {
                            definitionClass = Class.forName(DescriptorsUtil.binary(internalName), false, loader);
                        }
                        MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(definitionClass, MethodHandles.lookup());
                        helperClass = lookup.defineClass(helperBytes);
                    }
                    HELPERS.put(binary(helperInternalName), helperClass);
                    addedHelpers.add(binary(helperInternalName));
                } catch (ReflectiveOperationException | RuntimeException e) {
                    throw new MixtiException("Failed to define helper class " + helperInternalName, e);
                }

                MixinPlan plan = new MixinPlan(def, helperInternalName, targetInternalName, def.priority, sequence, owner);
                PLANS.computeIfAbsent(targetInternalName, k -> new CopyOnWriteArrayList<>()).add(plan);
                addedPlans.add(plan);
                retransformLoaded(inst, targetInternalName);
            }
            OWNER_MIXINS.computeIfAbsent(owner, k -> ConcurrentHashMap.newKeySet()).add(internalName);
        } catch (RuntimeException e) {
            for (MixinPlan plan : addedPlans) {
                CopyOnWriteArrayList<MixinPlan> list = PLANS.get(plan.targetInternalName());
                if (list != null) {
                    list.remove(plan);
                }
            }
            for (String helper : addedHelpers) {
                HELPERS.remove(helper);
            }
            REGISTERED_MIXINS.remove(registeredKey);
            throw e;
        }
    }

    private static Class<?> tryDefineHelper(ClassLoader loader, String helperInternalName, byte[] helperBytes) {
        if (loader == null) {
            return null;
        }
        try {
            Method method = loader.getClass().getMethod("defineMixtiHelper", String.class, byte[].class);
            Object result = method.invoke(loader, binary(helperInternalName), helperBytes);
            return result instanceof Class<?> ? (Class<?>) result : null;
        } catch (NoSuchMethodException e) {
            return null;
        } catch (ReflectiveOperationException e) {
            throw new MixtiException("Failed to define helper class " + helperInternalName, e);
        }
    }

    private static void retransformLoaded(Instrumentation inst, String targetInternalName) {
        String binaryName = binary(targetInternalName);
        List<Class<?>> targets = new ArrayList<>();
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (!c.isArray() && c.getName().equals(binaryName)) {
                targets.add(c);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        TRANSFORM_ERRORS.remove(targetInternalName);
        try {
            inst.retransformClasses(targets.toArray(new Class<?>[0]));
        } catch (Throwable e) {
            Throwable transformError = TRANSFORM_ERRORS.remove(targetInternalName);
            throw new MixtiException("Failed to retransform already-loaded target " + binaryName,
                    transformError != null ? transformError : e);
        }
        Throwable transformError = TRANSFORM_ERRORS.remove(targetInternalName);
        if (transformError != null) {
            throw new MixtiException("Failed to retransform already-loaded target " + binaryName,
                    transformError);
        }
    }

    private static final class Transformer implements ClassFileTransformer {
        @Override
        public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                ProtectionDomain protectionDomain, byte[] classfileBuffer) {
            if (className == null) {
                return null;
            }
            CopyOnWriteArrayList<MixinPlan> plans = PLANS.get(className);
            TargetTransformer.RetainedSchema retained = RETAINED_SCHEMA.get(className);
            if ((plans == null || plans.isEmpty()) && (retained == null || retained.isEmpty())) {
                return null;
            }
            try {
                boolean retransforming = classBeingRedefined != null;
                boolean schemaAllowed = retransforming && SCHEMA_LOADED_CLASSES.contains(className);
                TargetTransformer.TransformResult result = TargetTransformer.transform(
                        className, classfileBuffer,
                        plans == null ? Collections.<MixinPlan>emptyList() : plans,
                        loader, retransforming, schemaAllowed,
                        retained == null ? TargetTransformer.RetainedSchema.EMPTY : retained);
                if (result.retainedSchema() != null && !result.retainedSchema().isEmpty()) {
                    RETAINED_SCHEMA.put(className, result.retainedSchema());
                }
                if (!retransforming && result.schemaApplied()) {
                    SCHEMA_LOADED_CLASSES.add(className);
                    if (result.schemaOwners() != null && !result.schemaOwners().isEmpty()) {
                        java.util.Set<String> owners = SCHEMA_OWNERS.get(className);
                        if (owners == null) {
                            owners = ConcurrentHashMap.newKeySet();
                            java.util.Set<String> existing = SCHEMA_OWNERS.putIfAbsent(className, owners);
                            if (existing != null) owners = existing;
                        }
                        owners.addAll(result.schemaOwners());
                    }
                }
                if (result.bytes() == classfileBuffer) {
                    return null;
                }
                String dumpDir = System.getProperty("mixti.dump");
                if (dumpDir != null && !dumpDir.isEmpty()) {
                    try {
                        Path dir = Path.of(dumpDir);
                        Files.createDirectories(dir);
                        Files.write(dir.resolve(className.replace('/', '.') + ".class"), result.bytes());
                    } catch (IOException ignored) {
                    }
                }
                return result.bytes();
            } catch (Throwable e) {
                MixtiException wrapped = new MixtiException("Failed to transform target " + className, e);
                TRANSFORM_ERRORS.put(className, wrapped);
                if (classBeingRedefined == null) {
                    System.err.println("[Mixti] " + wrapped.getMessage());
                    wrapped.printStackTrace(System.err);
                }
                return null;
            }
        }
    }

    private static String binary(String internalName) {
        return internalName.replace('/', '.');
    }

    // ------------------------------------------------------------------
    // Agent bootstrap
    // ------------------------------------------------------------------

    private static Instrumentation ensureInstrumentation() {
        Instrumentation existing = instrumentation;
        if (existing != null) {
            return existing;
        }
        synchronized (LOCK) {
            if (instrumentation != null) {
                return instrumentation;
            }
            Object fromProperty = System.getProperties().get(MixtiAgent.INSTRUMENTATION_KEY);
            if (fromProperty instanceof Instrumentation inst) {
                installInstrumentation(inst);
                return inst;
            }
            Path agentJar = agentJar();
            String pid = Long.toString(ProcessHandle.current().pid());

            // If the JVM was started with -Djdk.attach.allowAttachSelf=true,
            // in-process attach is cheaper and has no extra process.
            if (trySelfAttach(pid, agentJar)) {
                fromProperty = System.getProperties().get(MixtiAgent.INSTRUMENTATION_KEY);
                if (fromProperty instanceof Instrumentation inst) {
                    installInstrumentation(inst);
                    return inst;
                }
            }

            String helperOutput = runAttachHelper(pid, agentJar);
            fromProperty = System.getProperties().get(MixtiAgent.INSTRUMENTATION_KEY);
            if (fromProperty instanceof Instrumentation inst) {
                installInstrumentation(inst);
                return inst;
            }
            throw new MixtiException("Dynamic agent attach failed"
                    + (helperOutput.isBlank() ? "" : ": " + helperOutput));
        }
    }

    private static boolean trySelfAttach(String pid, Path agentJar) {
        try {
            Class<?> vmClass = Class.forName("com.sun.tools.attach.VirtualMachine");
            Object vm = vmClass.getMethod("attach", String.class).invoke(null, pid);
            try {
                vmClass.getMethod("loadAgent", String.class).invoke(vm, agentJar.toString());
            } finally {
                try {
                    vmClass.getMethod("detach").invoke(vm);
                } catch (Throwable ignored) {
                }
            }
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private static String runAttachHelper(String pid, Path agentJar) {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process;
        try {
            process = new ProcessBuilder(
                    javaBin,
                    "-cp", agentJar.toString(),
                    AttachHelper.class.getName(),
                    pid,
                    agentJar.toString())
                    .redirectErrorStream(true)
                    .start();
        } catch (IOException e) {
            throw new MixtiException("Unable to start attach helper process", e);
        }
        String output = "";
        try {
            if (!process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "attach helper timed out";
            }
            byte[] bytes = process.getInputStream().readAllBytes();
            output = new String(bytes, StandardCharsets.UTF_8);
            int exit = process.exitValue();
            if (exit != 0) {
                return "helper exit " + exit + ": " + output;
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            process.destroyForcibly();
            throw new MixtiException("Attach helper process failed", e);
        }
        return output;
    }

    private static Path agentJar() {
        synchronized (LOCK) {
            if (cachedAgentJar != null && Files.exists(cachedAgentJar)) {
                return cachedAgentJar;
            }
            try {
                Path jar = Files.createTempFile("mixti-agent-", ".jar");
                jar.toFile().deleteOnExit();
                Manifest manifest = new Manifest();
                Attributes attrs = manifest.getMainAttributes();
                attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
                attrs.putValue("Agent-Class", MixtiAgent.class.getName());
                attrs.putValue("Premain-Class", MixtiAgent.class.getName());
                attrs.putValue("Can-Retransform-Classes", "true");
                attrs.putValue("Can-Redefine-Classes", "true");
                try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
                    addResourceEntry(out, MixtiAgent.class);
                    addResourceEntry(out, AttachHelper.class);
                }
                cachedAgentJar = jar;
                return jar;
            } catch (IOException e) {
                throw new MixtiException("Unable to create temporary agent jar", e);
            }
        }
    }

    private static void addResourceEntry(JarOutputStream out, Class<?> type) throws IOException {
        String entryName = type.getName().replace('.', '/') + ".class";
        InputStream in = type.getClassLoader().getResourceAsStream(entryName);
        if (in == null) {
            throw new IOException("Class resource not found: " + entryName);
        }
        try (in) {
            out.putNextEntry(new JarEntry(entryName));
            in.transferTo(out);
            out.closeEntry();
        }
    }

    private static byte[] readClassBytes(ClassLoader loader, String internalName) {
        String resource = internalName + ".class";
        InputStream in = loader == null ? ClassLoader.getSystemResourceAsStream(resource)
                : loader.getResourceAsStream(resource);
        if (in == null) {
            throw new MixtiException("Mixin class bytes not found: " + resource);
        }
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            in.transferTo(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new MixtiException("Failed to read mixin class bytes: " + resource, e);
        }
    }

    /** Small local helper to avoid exposing descriptor utilities publicly. */
    private static final class DescriptorsUtil {
        static String binary(String internal) {
            return internal.replace('/', '.');
        }
    }
}
