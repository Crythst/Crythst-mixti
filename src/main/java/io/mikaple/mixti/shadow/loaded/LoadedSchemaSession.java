package io.mikaple.mixti.shadow.loaded;

import io.mikaple.mixti.MixtiException;
import io.mikaple.mixti.internal.MixinPlan;
import io.mikaple.mixti.shadow.LiveInstanceSource;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Result of one explicit loaded-schema preparation; callers decide when to batch-swap. */
public final class LoadedSchemaSession {
    static final class PreparedTarget {
        final Class<?> targetClass;
        final Class<?> shadowClass;
        final String targetInternal;
        final String shadowInternal;
        final List<MixinPlan> plans;
        final Set<String> constructorDescs;
        final KlassSwapEngine engine;

        PreparedTarget(Class<?> targetClass, Class<?> shadowClass, String targetInternal,
                       String shadowInternal, List<MixinPlan> plans, Set<String> constructorDescs,
                       KlassSwapEngine engine) {
            this.targetClass = targetClass;
            this.shadowClass = shadowClass;
            this.targetInternal = targetInternal;
            this.shadowInternal = shadowInternal;
            this.plans = plans;
            this.constructorDescs = constructorDescs;
            this.engine = engine;
        }
    }

    private final Instrumentation instrumentation;
    private final LoadedSchemaTransformer transformer;
    private final Map<Class<?>, PreparedTarget> targets;
    private final List<GetClassUsageScanner.Warning> getClassWarnings;
    private final InstrumentationLiveInstanceSource defaultSource;
    private volatile NewPointRewriteReport lastRewriteReport;

    LoadedSchemaSession(Instrumentation instrumentation, LoadedSchemaTransformer transformer,
                        Map<Class<?>, PreparedTarget> targets,
                        List<GetClassUsageScanner.Warning> getClassWarnings) {
        this.instrumentation = instrumentation;
        this.transformer = transformer;
        this.targets = Collections.unmodifiableMap(new LinkedHashMap<>(targets));
        this.getClassWarnings = List.copyOf(getClassWarnings);
        this.defaultSource = new InstrumentationLiveInstanceSource("instrumentation", instrumentation);
    }

    public List<Class<?>> targetClasses() {
        return new ArrayList<>(targets.keySet());
    }

    public Class<?> shadowClass(Class<?> targetClass) {
        PreparedTarget target = targets.get(targetClass);
        if (target == null) {
            throw new MixtiException("Target was not prepared in this loaded-schema session: "
                    + (targetClass == null ? "null" : targetClass.getName()));
        }
        return target.shadowClass;
    }

    public List<GetClassUsageScanner.Warning> getClassWarnings() {
        return getClassWarnings;
    }

    public NewPointRewriteReport lastNewPointReport() {
        return lastRewriteReport;
    }

    /**
     * Explicitly retransforms all currently loaded modifiable classes that reference
     * prepared targets, replacing NEW T + INVOKESPECIAL T.&lt;init&gt; with T$$Mixti.
     * Classes loaded later and reflective Constructor.newInstance are not rewritten;
     * those instances remain T and can be captured by a later batch swap.
     */
    public NewPointRewriteReport rewriteNewPoints() {
        List<Class<?>> candidates = new ArrayList<>();
        for (Class<?> c : instrumentation.getAllLoadedClasses()) {
            if (c == null || c.isArray() || c.isPrimitive()) continue;
            if (!instrumentation.isModifiableClass(c)) continue;
            String name = c.getName();
            if (name.startsWith("java.") || name.startsWith("javax.")
                    || name.startsWith("jdk.") || name.startsWith("sun.")
                    || name.startsWith("com.sun.")) {
                continue;
            }
            byte[] bytes = LoadedClassBytes.read(c);
            if (bytes == null) continue;
            boolean references = false;
            for (PreparedTarget target : targets.values()) {
                if (NewPointRewriter.referencesName(bytes, target.targetInternal)) {
                    references = true;
                    break;
                }
            }
            if (references) candidates.add(c);
        }
        long before = transformer.rewrittenSites();
        LoadedSchemaTransformer.retransform(instrumentation, transformer,
                candidates.toArray(new Class<?>[0]));
        int sites = (int) Math.min(Integer.MAX_VALUE, transformer.rewrittenSites() - before);
        List<String> targetNames = new ArrayList<>();
        for (PreparedTarget target : targets.values()) targetNames.add(target.targetInternal);
        NewPointRewriteReport report = new NewPointRewriteReport(candidates.size(), sites, targetNames);
        lastRewriteReport = report;
        System.out.println("[Mixti][loaded-schema] newPointRewrite candidateClasses=" + candidates.size()
                + " rewrittenSites=" + sites + " targets=" + targetNames);
        return report;
    }

    public LoadedSchemaSwapStats swapInstances(Class<?> targetClass) {
        return swapInstances(targetClass, defaultSource, true);
    }

    public LoadedSchemaSwapStats swapInstances(Class<?> targetClass, LiveInstanceSource source) {
        return swapInstances(targetClass, source, true);
    }

    /**
     * Explicit batch swap entry. No class-loading hook calls this automatically.
     */
    public LoadedSchemaSwapStats swapInstances(Class<?> targetClass, LiveInstanceSource source, boolean log) {
        PreparedTarget target = targets.get(targetClass);
        if (target == null) {
            throw new MixtiException("Target was not prepared in this loaded-schema session: "
                    + (targetClass == null ? "null" : targetClass.getName()));
        }
        if (source == null) {
            throw new IllegalArgumentException("source is required");
        }
        List<Object> snapshot = source.snapshot(targetClass);
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        LoadedSchemaSwapStats stats = new LoadedSchemaSwapStats();
        for (Object obj : snapshot) {
            if (seen.put(obj, Boolean.TRUE) != null) continue;
            stats.observed++;
            if (obj == null) {
                stats.skippedClassMismatch++;
                continue;
            }
            Class<?> cls = obj.getClass();
            if (cls == target.shadowClass) {
                stats.skippedAlreadyShadow++;
                if (log) {
                    System.out.println("[Mixti][loaded-schema] SWAP_SKIP source=" + source.name()
                            + " reason=already_shadow class=" + cls.getName());
                }
                continue;
            }
            if (Modifier.isFinal(cls.getModifiers()) || Modifier.isFinal(targetClass.getModifiers())) {
                stats.skippedFinal++;
                if (log) {
                    System.out.println("[Mixti][loaded-schema] SWAP_SKIP source=" + source.name()
                            + " reason=final class=" + cls.getName());
                }
                continue;
            }
            if (cls != targetClass) {
                stats.skippedClassMismatch++;
                if (log) {
                    System.out.println("[Mixti][loaded-schema] SWAP_SKIP source=" + source.name()
                            + " reason=class_mismatch class=" + cls.getName());
                }
                continue;
            }
            if (!target.engine.swap(obj, target.shadowClass)) {
                stats.swapFailed++;
                if (log) {
                    System.out.println("[Mixti][loaded-schema] SWAP_FAIL source=" + source.name()
                            + " class=" + cls.getName());
                }
            } else {
                stats.swapped++;
            }
        }
        if (log) {
            System.out.println("[Mixti][loaded-schema] batchSwap target=" + targetClass.getName()
                    + " shadow=" + target.shadowClass.getName()
                    + " source=" + source.name() + " " + stats.summary());
        }
        return stats;
    }
}
