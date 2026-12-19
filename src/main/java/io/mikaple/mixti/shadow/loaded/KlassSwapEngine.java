package io.mikaple.mixti.shadow.loaded;

import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Klass-pointer swap engine for already-loaded Mixti schema shadows.
 * Uses ordinary Java references passed through a volatile field barrier before CAS.
 * Uses sun.misc.Unsafe so tests/runtime do not require --add-exports for jdk.internal.misc.
 */
final class KlassSwapEngine {
    private static final Unsafe U = findUnsafe();

    static class P00 { }
    static class P01 { }
    static class P02 { }
    static class P03 { }
    static class P04 { }
    static class P05 { }
    static class P06 { }
    static class P07 { }
    static class P08 { }
    static class P09 { }
    static class P10 { }
    static class P11 { }
    static class P12 { }
    static class P13 { }
    static class P14 { }
    static class P15 { }

    private static final class RefHolder {
        static volatile Object ref;
    }

    private final boolean compact;
    private final int klassWordSize;
    private final int shift;
    private final long mask;
    private final Map<Class<?>, Long> klassBitsCache = new ConcurrentHashMap<>();

    private KlassSwapEngine(boolean compact, int klassWordSize, int shift, long mask) {
        this.compact = compact;
        this.klassWordSize = klassWordSize;
        this.shift = shift;
        this.mask = mask;
    }

    static KlassSwapEngine create() {
        try {
            List<Long> headers = new ArrayList<>();
            headers.add(U.getLong(new Object(), 0L));
            headers.add(U.getLong(new int[0], 0L));
            headers.add(U.getLong(new long[0], 0L));
            headers.add(U.getLong(new Object[0], 0L));
            Class<?>[] probes = {P00.class, P01.class, P02.class, P03.class, P04.class, P05.class,
                    P06.class, P07.class, P08.class, P09.class, P10.class, P11.class,
                    P12.class, P13.class, P14.class, P15.class};
            for (Class<?> c : probes) {
                headers.add(U.getLong(U.allocateInstance(c), 0L));
            }
            long varying = 0;
            for (int i = 0; i < headers.size(); i++) {
                for (int j = i + 1; j < headers.size(); j++) {
                    varying |= headers.get(i) ^ headers.get(j);
                }
            }
            int minBit = Long.numberOfTrailingZeros(varying);
            boolean compact = minBit > 0 && minBit < 63;
            if (compact) {
                long mask = -1L << minBit;
                verifyNonKlassDoesNotTouchMask(mask, P00.class);
                return new KlassSwapEngine(true, 8, minBit, mask);
            }
            Object a = U.allocateInstance(P00.class);
            Object b = U.allocateInstance(P01.class);
            int aInt = U.getInt(a, 8L);
            int bInt = U.getInt(b, 8L);
            long aLong = U.getLong(a, 8L);
            long bLong = U.getLong(b, 8L);
            if (aInt != bInt && (aLong >>> 32) == 0 && (bLong >>> 32) == 0) {
                return new KlassSwapEngine(false, 4, 0, 0xffffffffL);
            }
            return new KlassSwapEngine(false, 8, 0, -1L);
        } catch (InstantiationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void verifyNonKlassDoesNotTouchMask(long mask, Class<?> type) throws InstantiationException {
        Object hashSample = U.allocateInstance(type);
        long before = U.getLong(hashSample, 0L);
        System.identityHashCode(hashSample);
        long after = U.getLong(hashSample, 0L);
        if (((before ^ after) & mask) != 0) {
            throw new IllegalStateException("identity hash bits overlap derived klass mask");
        }
        Object lockSample = U.allocateInstance(type);
        long lockBefore = U.getLong(lockSample, 0L);
        synchronized (lockSample) {
            if (((U.getLong(lockSample, 0L) ^ lockBefore) & mask) != 0) {
                throw new IllegalStateException("lock bits overlap derived klass mask");
            }
        }
    }

    boolean isCompact() {
        return compact;
    }

    int shift() {
        return shift;
    }

    long mask() {
        return mask;
    }

    int klassWordSize() {
        return klassWordSize;
    }

    private long klassBits(Class<?> clazz) {
        return klassBitsCache.computeIfAbsent(clazz, c -> {
            try {
                Object sample = U.allocateInstance(c);
                if (compact) {
                    return U.getLong(sample, 0L) & mask;
                }
                return klassWordSize == 4
                        ? (U.getInt(sample, 8L) & 0xffffffffL) : U.getLong(sample, 8L);
            } catch (InstantiationException e) {
                throw new IllegalStateException("Cannot allocate " + c.getName(), e);
            }
        });
    }

    private static Object throughBarrier(Object obj) {
        RefHolder.ref = obj;
        return RefHolder.ref;
    }

    boolean swap(Object input, Class<?> shadowClass) {
        Object obj = throughBarrier(input);
        long shadowBits = klassBits(shadowClass);
        for (int attempt = 0; attempt < 64; attempt++) {
            if (compact) {
                long current = U.getLong(obj, 0L);
                long desired = (current & ~mask) | (shadowBits & mask);
                if (U.compareAndSwapLong(obj, 0L, current, desired)) {
                    if ((U.getLong(obj, 0L) & mask) == (shadowBits & mask)) {
                        return true;
                    }
                }
            } else if (klassWordSize == 4) {
                int current = U.getInt(obj, 8L);
                int desired = (int) shadowBits;
                if (U.compareAndSwapInt(obj, 8L, current, desired)) {
                    if ((U.getInt(obj, 8L) & 0xffffffffL) == (shadowBits & 0xffffffffL)) {
                        return true;
                    }
                }
            } else {
                long current = U.getLong(obj, 8L);
                if (U.compareAndSwapLong(obj, 8L, current, shadowBits)) {
                    if (U.getLong(obj, 8L) == shadowBits) {
                        return true;
                    }
                }
            }
            Thread.yield();
        }
        return false;
    }

    static Object allocateSample(Class<?> type) {
        try {
            return U.allocateInstance(type);
        } catch (InstantiationException e) {
            throw new IllegalStateException("Cannot allocate sample for " + type.getName(), e);
        }
    }

    @Override
    public String toString() {
        return (compact ? "compact" : "noncompact") + " klassWordSize=" + klassWordSize
                + " shift=" + shift + " mask=0x" + Long.toHexString(mask);
    }

    private static Unsafe findUnsafe() {
        try {
            Field field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (Unsafe) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
