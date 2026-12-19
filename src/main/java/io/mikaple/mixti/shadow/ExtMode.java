package io.mikaple.mixti.shadow;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Slack-slot ({@code $ext}) storage mode. The generated shadow class declares
 * a reference field named {@code $ext} that fits in existing object padding;
 * the field holds a per-target extension bucket.
 */
public final class ExtMode implements StorageMode {
    private final VarHandle extHandle;
    private final long extOffset;
    private final Class<?> shadowClass;

    public ExtMode(Class<?> shadowClass, long extOffset) {
        this.shadowClass = shadowClass;
        this.extOffset = extOffset;
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(shadowClass, MethodHandles.lookup());
            this.extHandle = lookup.findVarHandle(shadowClass, "$ext", Object.class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("Unable to resolve $ext VarHandle on " + shadowClass.getName(), e);
        }
    }

    public long extOffset() {
        return extOffset;
    }

    public Class<?> shadowClass() {
        return shadowClass;
    }

    @Override
    public String name() {
        return "ext";
    }

    @Override
    public Object get(Object target, String mixin, String field) {
        Object bucket = readExt(target);
        if (!(bucket instanceof ConcurrentHashMap<?, ?> map)) {
            return null;
        }
        return map.get(storageKey(mixin, field));
    }

    @Override
    public void set(Object target, String mixin, String field, Object value) {
        Object bucket = readExt(target);
        if (!(bucket instanceof ConcurrentHashMap<?, ?>)) {
            synchronized (target) {
                bucket = readExt(target);
                if (!(bucket instanceof ConcurrentHashMap<?, ?>)) {
                    ConcurrentHashMap<String, Object> created = new ConcurrentHashMap<>();
                    writeExt(target, created);
                    bucket = created;
                }
            }
        }
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<String, Object> map = (ConcurrentHashMap<String, Object>) bucket;
        String key = storageKey(mixin, field);
        if (value == null) {
            map.remove(key);
        } else {
            map.put(key, value);
        }
    }

    private static String storageKey(String mixin, String field) {
        return mixin + "#" + field;
    }

    private Object readExt(Object target) {
        return extHandle.get(target);
    }

    private void writeExt(Object target, Object value) {
        // VarHandle.set performs the GC store barrier (including generational ZGC
        // remembered-set maintenance) required for the $ext reference field.
        extHandle.set(target, value);
    }
}
