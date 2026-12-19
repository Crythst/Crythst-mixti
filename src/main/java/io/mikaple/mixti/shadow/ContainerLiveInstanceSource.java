package io.mikaple.mixti.shadow;

import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Java-side container implementation of {@link LiveInstanceSource}.
 *
 * <p>Roots may be nested containers: {@link Map} (keys and values scanned),
 * {@link Iterable}, arrays, and {@link WeakReference} (referent scanned when
 * still alive). Scans never call target {@code equals}/{@code hashCode}; all
 * identity bookkeeping uses {@link IdentityHashMap}. Targets are returned as
 * ordinary Java references.</p>
 */
public class ContainerLiveInstanceSource implements LiveInstanceSource {
    private static final int MAX_DEPTH = 64;

    private final String name;
    private final CopyOnWriteArrayList<Object> roots = new CopyOnWriteArrayList<>();

    public ContainerLiveInstanceSource(String name, Object... roots) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("name is required");
        }
        this.name = name;
        if (roots != null) {
            for (Object root : roots) {
                if (root != null) {
                    this.roots.add(root);
                }
            }
        }
    }

    public void addRoot(Object root) {
        if (root != null) {
            roots.add(root);
        }
    }

    public void removeRoot(Object root) {
        roots.removeIf(r -> r == root);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public List<Object> snapshot(Class<?> targetClass) {
        return snapshotRoots(roots, targetClass);
    }

    /** Scans an arbitrary root snapshot (used by instrumented/adapter sources). */
    public static List<Object> snapshotRoots(Iterable<?> roots, Class<?> targetClass) {
        if (roots == null) {
            throw new IllegalArgumentException("roots is required");
        }
        if (targetClass == null) {
            throw new IllegalArgumentException("targetClass is required");
        }
        IdentityHashMap<Object, Boolean> seenContainers = new IdentityHashMap<>();
        IdentityHashMap<Object, Boolean> seenTargets = new IdentityHashMap<>();
        List<Object> result = new ArrayList<>();
        for (Object root : roots) {
            scan(root, targetClass, seenContainers, seenTargets, result, 0);
        }
        return result;
    }

    private static void scan(Object obj, Class<?> targetClass,
                             IdentityHashMap<Object, Boolean> seenContainers,
                             IdentityHashMap<Object, Boolean> seenTargets,
                             List<Object> result, int depth) {
        if (obj == null || depth > MAX_DEPTH) {
            return;
        }
        if (obj instanceof WeakReference<?> weak) {
            scan(weak.get(), targetClass, seenContainers, seenTargets, result, depth + 1);
            return;
        }
        if (targetClass.isInstance(obj)) {
            if (seenTargets.put(obj, Boolean.TRUE) == null) {
                result.add(obj);
            }
            return;
        }
        if (seenContainers.put(obj, Boolean.TRUE) != null) {
            return;
        }
        if (obj instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                scan(e.getKey(), targetClass, seenContainers, seenTargets, result, depth + 1);
                scan(e.getValue(), targetClass, seenContainers, seenTargets, result, depth + 1);
            }
            return;
        }
        if (obj instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                scan(element, targetClass, seenContainers, seenTargets, result, depth + 1);
            }
            return;
        }
        Class<?> type = obj.getClass();
        if (type.isArray()) {
            int length = Array.getLength(obj);
            for (int i = 0; i < length; i++) {
                scan(Array.get(obj, i), targetClass, seenContainers, seenTargets, result, depth + 1);
            }
        }
    }
}
