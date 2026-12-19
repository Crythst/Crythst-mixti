package io.mikaple.mixti.shadow;

import java.util.List;

/**
 * Source of live Java instances for an already-loaded class. Implementations
 * return ordinary Java references only (no JVMTI / raw addresses).
 */
public interface LiveInstanceSource {
    String name();

    /**
     * Returns the currently live instances assignable to {@code targetClass}
     * reachable from this source, de-duplicated by identity.
     */
    List<Object> snapshot(Class<?> targetClass);
}
