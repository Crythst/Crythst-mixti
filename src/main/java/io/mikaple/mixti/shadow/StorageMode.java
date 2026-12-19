package io.mikaple.mixti.shadow;

/** Unified interface for mixin-private field storage strategies. */
public interface StorageMode {
    String name();

    Object get(Object target, String mixin, String field);

    void set(Object target, String mixin, String field, Object value);
}
