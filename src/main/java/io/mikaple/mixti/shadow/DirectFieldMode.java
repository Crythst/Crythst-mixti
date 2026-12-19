package io.mikaple.mixti.shadow;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Direct-field mode for a reference field reserved on the target class at load
 * time by a premain ClassFileTransformer. The field is {@code $mixti_ext}; no
 * klass-pointer swap is required to add it and the class layout is fixed before
 * any instance exists. It stores a per-target ConcurrentHashMap bucket.
 */
public final class DirectFieldMode implements StorageMode {
    public static final String FIELD_NAME = "$mixti_ext";

    private final Class<?> targetClass;
    private final VarHandle extHandle;

    public DirectFieldMode(Class<?> targetClass) {
        if (targetClass == null) {
            throw new IllegalArgumentException("targetClass is required");
        }
        Field field = findField(targetClass);
        if (field == null) {
            throw new IllegalStateException("Target " + targetClass.getName()
                    + " has no load-time reserved " + FIELD_NAME + " field");
        }
        String problem = validate(field);
        if (problem != null) {
            throw new IllegalStateException("Target " + targetClass.getName() + ": " + problem);
        }
        this.targetClass = targetClass;
        try {
            Class<?> declaring = field.getDeclaringClass();
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(declaring, MethodHandles.lookup());
            this.extHandle = lookup.findVarHandle(declaring, FIELD_NAME, Object.class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("Unable to resolve $" + "mixti_ext VarHandle on "
                    + targetClass.getName(), e);
        }
    }

    public Class<?> targetClass() {
        return targetClass;
    }

    public static String unavailableReason(Class<?> targetClass) {
        if (targetClass == null) {
            return "target class not provided";
        }
        Field field = findField(targetClass);
        if (field == null) {
            return "target has no load-time reserved " + FIELD_NAME + " field";
        }
        return validate(field);
    }

    private static Field findField(Class<?> targetClass) {
        for (Class<?> c = targetClass; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(FIELD_NAME);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static String validate(Field field) {
        if (Modifier.isStatic(field.getModifiers())) {
            return FIELD_NAME + " is static, expected instance field";
        }
        if (field.getType().isPrimitive()) {
            return FIELD_NAME + " is primitive (" + field.getType().getName() + "), expected reference field";
        }
        if (!field.getType().isAssignableFrom(Object.class)) {
            return FIELD_NAME + " type " + field.getType().getName() + " cannot hold arbitrary Object bucket";
        }
        return null;
    }

    @Override
    public String name() {
        return "direct-field";
    }

    @Override
    public Object get(Object target, String mixin, String field) {
        if (target == null) {
            throw new NullPointerException("Cannot read mixin field " + mixin + "." + field + " on null target");
        }
        Object bucket = readExt(target);
        if (!(bucket instanceof ConcurrentHashMap<?, ?> map)) {
            return null;
        }
        return map.get(storageKey(mixin, field));
    }

    @Override
    public void set(Object target, String mixin, String field, Object value) {
        if (target == null) {
            throw new NullPointerException("Cannot write mixin field " + mixin + "." + field + " on null target");
        }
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
        return StorageKeys.of(mixin, field);
    }

    private Object readExt(Object target) {
        return extHandle.get(target);
    }

    private void writeExt(Object target, Object value) {
        // VarHandle.set performs the GC store barrier for the reference field.
        extHandle.set(target, value);
    }
}
