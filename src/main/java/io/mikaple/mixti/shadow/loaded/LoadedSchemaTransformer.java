package io.mikaple.mixti.shadow.loaded;

import io.mikaple.mixti.MixtiException;
import io.mikaple.mixti.internal.MixinPlan;
import io.mikaple.mixti.internal.TargetTransformer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Opt-in retransform transformer for loaded-schema klass swap: method bodies and NEW-point rewrites. */
final class LoadedSchemaTransformer implements ClassFileTransformer {
    private static final Map<Instrumentation, LoadedSchemaTransformer> INSTANCES =
            Collections.synchronizedMap(new IdentityHashMap<>());

    private final Map<String, List<MixinPlan>> targetPlans = new ConcurrentHashMap<>();
    private final Map<String, String> newPointShadows = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> newPointCtors = new ConcurrentHashMap<>();
    private final AtomicLong rewrittenSites = new AtomicLong();
    private final AtomicReference<Throwable> lastError = new AtomicReference<>();

    static LoadedSchemaTransformer install(Instrumentation instrumentation) {
        synchronized (INSTANCES) {
            LoadedSchemaTransformer existing = INSTANCES.get(instrumentation);
            if (existing != null) {
                return existing;
            }
            LoadedSchemaTransformer transformer = new LoadedSchemaTransformer();
            instrumentation.addTransformer(transformer, true);
            INSTANCES.put(instrumentation, transformer);
            return transformer;
        }
    }

    void registerTargetPlans(String targetInternalName, List<MixinPlan> plans) {
        targetPlans.put(targetInternalName, List.copyOf(plans));
    }

    void registerNewPointRule(String targetInternalName, String shadowInternalName, Set<String> ctors) {
        newPointShadows.put(targetInternalName, shadowInternalName);
        newPointCtors.put(targetInternalName, Set.copyOf(ctors));
    }

    long rewrittenSites() {
        return rewrittenSites.get();
    }

    void clearError() {
        lastError.set(null);
    }

    Throwable consumeError() {
        return lastError.getAndSet(null);
    }

    @Override
    public byte[] transform(Module module, ClassLoader loader, String className,
                            Class<?> classBeingRedefined, ProtectionDomain protectionDomain,
                            byte[] classfileBuffer) {
        if (className == null || classBeingRedefined == null) {
            return null;
        }
        try {
            byte[] current = classfileBuffer;
            boolean changed = false;
            List<MixinPlan> plans = targetPlans.get(className);
            if (plans != null && !plans.isEmpty()) {
                byte[] patched = TargetTransformer.transformMethodsOnly(className, current, plans, loader);
                if (patched != current) {
                    current = patched;
                    changed = true;
                }
            }
            if (!newPointShadows.isEmpty()) {
                NewPointRewriter.Result result = NewPointRewriter.rewrite(
                        current, className, newPointShadows, newPointCtors, loader);
                if (result.changed()) {
                    current = result.bytes();
                    changed = true;
                    rewrittenSites.addAndGet(result.rewrittenSites());
                }
            }
            return changed ? current : null;
        } catch (Throwable e) {
            lastError.compareAndSet(null, e);
            return null;
        }
    }

    static void retransform(Instrumentation inst, LoadedSchemaTransformer transformer,
                            Class<?>... classes) {
        if (classes.length == 0) return;
        transformer.clearError();
        try {
            inst.retransformClasses(classes);
        } catch (Throwable e) {
            Throwable stored = transformer.consumeError();
            throw new MixtiException("Failed to retransform classes for loaded-schema shadow", stored != null ? stored : e);
        }
        Throwable stored = transformer.consumeError();
        if (stored != null) {
            throw new MixtiException("Loaded-schema transformer failed", stored);
        }
    }
}
