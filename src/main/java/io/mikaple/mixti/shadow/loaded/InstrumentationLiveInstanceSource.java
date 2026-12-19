package io.mikaple.mixti.shadow.loaded;

import io.mikaple.mixti.shadow.ContainerLiveInstanceSource;
import io.mikaple.mixti.shadow.LiveInstanceSource;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Real Java-side LiveInstanceSource for repository test targets: uses
 * Instrumentation.getAllLoadedClasses() to find static container/root fields
 * in the target's class loader, then scans them through the shared Java
 * container scanner (maps/iterables/arrays/weak references). No JVMTI and no
 * game-specific structures; future Fabric/Forge adapters can provide richer sources.
 */
public final class InstrumentationLiveInstanceSource implements LiveInstanceSource {
    private final String name;
    private final Instrumentation instrumentation;

    public InstrumentationLiveInstanceSource(String name, Instrumentation instrumentation) {
        this.name = name == null ? "instrumentation" : name;
        if (instrumentation == null) {
            throw new IllegalArgumentException("instrumentation is required");
        }
        this.instrumentation = instrumentation;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public List<Object> snapshot(Class<?> targetClass) {
        if (targetClass == null) throw new IllegalArgumentException("targetClass is required");
        List<Object> roots = new ArrayList<>();
        ClassLoader targetLoader = targetClass.getClassLoader();
        for (Class<?> holder : instrumentation.getAllLoadedClasses()) {
            if (holder == null || holder.isArray() || holder.isPrimitive()) continue;
            if (holder.getClassLoader() != targetLoader) continue;
            String holderName = holder.getName();
            if (holderName.startsWith("java.") || holderName.startsWith("javax.")
                    || holderName.startsWith("jdk.") || holderName.startsWith("sun.")
                    || holderName.startsWith("com.sun.")) {
                continue;
            }
            Field[] fields;
            try {
                fields = holder.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field field : fields) {
                if (!Modifier.isStatic(field.getModifiers())) continue;
                if (field.getType().isPrimitive()) continue;
                try {
                    if (!field.trySetAccessible()) continue;
                    Object value = field.get(null);
                    if (value != null) roots.add(value);
                } catch (Throwable ignored) {
                }
            }
        }
        return ContainerLiveInstanceSource.snapshotRoots(roots, targetClass);
    }
}
