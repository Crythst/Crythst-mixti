package io.mikaple.mixti.shadow;

import java.util.Objects;

/** Per-thread one-entry cache for the immutable "mixin#field" storage key. */
final class StorageKeys {
    private static final class Cache {
        String mixin;
        String field;
        String key;
    }

    private static final ThreadLocal<Cache> CACHE = ThreadLocal.withInitial(Cache::new);

    private StorageKeys() {
    }

    static String of(String mixin, String field) {
        Cache c = CACHE.get();
        if (c.key != null && Objects.equals(c.mixin, mixin) && Objects.equals(c.field, field)) {
            return c.key;
        }
        c.mixin = mixin;
        c.field = field;
        c.key = mixin + "#" + field;
        return c.key;
    }
}
