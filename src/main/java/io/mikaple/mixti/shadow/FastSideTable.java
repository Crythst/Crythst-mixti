package io.mikaple.mixti.shadow;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Striped/lock-free side table with the same public getSide/setSide signatures
 * and observable semantics as {@code ShadowSupport.getSide/setSide}, without
 * the single global synchronized monitor. Each stripe uses a ConcurrentHashMap
 * and drains its own ReferenceQueue so dead weak keys are expunged without a
 * global lock.
 */
public final class FastSideTable {
    private static final int STRIPE_COUNT = 64;
    private static final int STRIPE_MASK = STRIPE_COUNT - 1;
    private static final Stripe[] STRIPES = new Stripe[STRIPE_COUNT];
    private static final ThreadLocal<LookupKey> LOOKUP = ThreadLocal.withInitial(LookupKey::new);

    static {
        for (int i = 0; i < STRIPE_COUNT; i++) {
            STRIPES[i] = new Stripe();
        }
    }

    private FastSideTable() {
    }

    public static Object getSide(Object target, String mixin, String field) {
        if (target == null) {
            throw new NullPointerException("Cannot read mixin field " + mixin + "." + field + " on null target");
        }
        int hash = System.identityHashCode(target);
        Stripe stripe = STRIPES[hash & STRIPE_MASK];
        String key = sideKey(mixin, field);
        stripe.expunge();
        ConcurrentHashMap<WeakKey, ConcurrentHashMap<String, Object>> map = stripe.maps;
        LookupKey lookup = LOOKUP.get();
        lookup.target = target;
        lookup.hash = hash;
        ConcurrentHashMap<String, Object> values;
        try {
            values = map.get(lookup);
        } finally {
            lookup.target = null;
        }
        return values == null ? null : values.get(key);
    }

    public static void setSide(Object target, String mixin, String field, Object value) {
        if (target == null) {
            throw new NullPointerException("Cannot write mixin field " + mixin + "." + field + " on null target");
        }
        int hash = System.identityHashCode(target);
        Stripe stripe = STRIPES[hash & STRIPE_MASK];
        String key = sideKey(mixin, field);
        stripe.expunge();
        ConcurrentHashMap<WeakKey, ConcurrentHashMap<String, Object>> maps = stripe.maps;
        LookupKey lookup = LOOKUP.get();
        lookup.target = target;
        lookup.hash = hash;
        ConcurrentHashMap<String, Object> values;
        try {
            values = maps.get(lookup);
        } finally {
            lookup.target = null;
        }
        if (values == null) {
            if (value == null) {
                return;
            }
            WeakKey newKey = new WeakKey(target, stripe.queue, hash);
            ConcurrentHashMap<String, Object> created = new ConcurrentHashMap<>();
            ConcurrentHashMap<String, Object> existing = maps.putIfAbsent(newKey, created);
            values = existing == null ? created : existing;
        }
        if (value == null) {
            values.remove(key);
        } else {
            values.put(key, value);
        }
    }

    /** Diagnostic for leak checks: expunge dead weak keys and return the remaining key count. */
    public static int liveKeyCount() {
        int total = 0;
        for (Stripe stripe : STRIPES) {
            stripe.expunge();
            total += stripe.maps.size();
        }
        return total;
    }

    private static String sideKey(String mixin, String field) {
        return StorageKeys.of(mixin, field);
    }

    private static final class Stripe {
        final ConcurrentHashMap<WeakKey, ConcurrentHashMap<String, Object>> maps = new ConcurrentHashMap<>();
        final ReferenceQueue<Object> queue = new ReferenceQueue<>();

        void expunge() {
            Object ref;
            while ((ref = queue.poll()) != null) {
                maps.remove(ref);
            }
        }
    }

    private static final class WeakKey extends WeakReference<Object> {
        private final int hash;

        WeakKey(Object referent, ReferenceQueue<Object> queue, int hash) {
            super(referent, queue);
            this.hash = hash;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj instanceof WeakKey other) {
                Object a = get();
                return a != null && a == other.get();
            }
            if (obj instanceof LookupKey other) {
                Object a = get();
                return a != null && a == other.target;
            }
            return false;
        }
    }

    /** Reusable per-thread lookup key; CHM.get calls lookupKey.equals(storedWeakKey). */
    private static final class LookupKey {
        Object target;
        int hash;

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj instanceof WeakKey other) {
                return target == other.get();
            }
            return false;
        }
    }
}
