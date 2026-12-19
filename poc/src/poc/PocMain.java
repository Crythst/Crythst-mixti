package poc;

import jdk.internal.misc.Unsafe;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Stage 1 PoC: klass-pointer swapping for already-loaded Target instances.
 * All object references used for swapping are normal Java references (the
 * reference is also round-tripped through a volatile field to force a load
 * barrier); no raw JVMTI addresses are used.
 */
public final class PocMain {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static volatile Object garbageSink;

    // Distinct classes with no instance fields, used to derive the compact-header klass bit range.
    static class Probe00 { }
    static class Probe01 { }
    static class Probe02 { }
    static class Probe03 { }
    static class Probe04 { }
    static class Probe05 { }
    static class Probe06 { }
    static class Probe07 { }
    static class Probe08 { }
    static class Probe09 { }
    static class Probe10 { }
    static class Probe11 { }
    static class Probe12 { }
    static class Probe13 { }
    static class Probe14 { }
    static class Probe15 { }

    static final class Layout {
        final boolean compact;
        final int klassOffset;
        final int klassWordSize;
        final int shift;
        final long mask;
        final long targetKlassBits;
        final long shadowKlassBits;
        final Class<?> shadowClass;

        Layout(boolean compact, int klassOffset, int klassWordSize, int shift, long mask,
               long targetKlassBits, long shadowKlassBits, Class<?> shadowClass) {
            this.compact = compact;
            this.klassOffset = klassOffset;
            this.klassWordSize = klassWordSize;
            this.shift = shift;
            this.mask = mask;
            this.targetKlassBits = targetKlassBits;
            this.shadowKlassBits = shadowKlassBits;
            this.shadowClass = shadowClass;
        }

        @Override
        public String toString() {
            return (compact ? "compact" : "noncompact")
                    + " klassOffset=" + klassOffset
                    + " klassWordSize=" + klassWordSize
                    + " shift=" + shift
                    + " width=" + (mask == -1L ? 64 : Long.bitCount(mask))
                    + " mask=0x" + Long.toHexString(mask)
                    + " targetBits=0x" + Long.toHexString(targetKlassBits)
                    + " shadowBits=0x" + Long.toHexString(shadowKlassBits);
        }
    }

    private record Snapshot(long word0, long klassWord) { }

    private record StressStats(String name, int objects, int swapFail, int immediateClassFail,
                               int revertedToTarget, int notShadow, int xBad, int helloBad,
                               int extraBad, int hashBad, int workerErrors,
                               long gcBefore, long gcAfter, long allocatedMb) { }

    private PocMain() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("POC_JDK=" + System.getProperty("java.version")
                + " VM=" + System.getProperty("java.vm.name")
                + " ARGS=" + String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
        Instrumentation inst = (Instrumentation) System.getProperties().get("poc.instrumentation");
        check(inst != null, "missing -javaagent Instrumentation for getObjectSize check");

        // 1) Create Target instance and warm it up 300k calls BEFORE the Shadow class is defined/loaded.
        Target warm = new Target(12345);
        check("original".equals(warm.hello()), "warm target hello should be original");
        long warmSum = 0;
        for (int i = 0; i < 300_000; i++) {
            String s = warm.hello();
            if (!"original".equals(s)) {
                throw new AssertionError("warmup target hello changed at " + i + ": " + s);
            }
            warmSum += s.length();
        }
        check(warmSum == 300_000L * 8L, "warmup sum mismatch: " + warmSum);
        System.out.println("WARMUP_OK calls=300000 result=" + warm.hello());

        // 2) Define Shadow through the target's ClassLoader using MethodHandles.privateLookupIn.
        byte[] shadowBytes = readResource("/poc/Shadow.class");
        MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(Target.class, MethodHandles.lookup());
        Class<?> shadowClass = lookup.defineClass(shadowBytes);
        check(shadowClass.getName().equals("poc.Shadow"), "unexpected shadow name " + shadowClass.getName());
        check(shadowClass.getClassLoader() == Target.class.getClassLoader(), "shadow loader mismatch");
        check(shadowClass.getSuperclass() == Target.class, "shadow superclass mismatch");
        check(Extra.class.isAssignableFrom(shadowClass), "shadow does not implement Extra");
        System.out.println("SHADOW_DEFINED via=privateLookupIn loader=" + shadowClass.getClassLoader());

        // 3) allocateInstance sample and verify identical size / field offsets.
        Object shadowSample = U.allocateInstance(shadowClass);
        checkLayoutAndSize(warm, shadowSample, shadowClass, inst);

        // 4) Derive header layout/mask experimentally (no hard-coded 22-bit mask).
        Layout layout = probeLayout(shadowClass);
        System.out.println("HEADER_LAYOUT " + layout);

        // 5) Basic swap of the warmed instance.
        Snapshot before = snapshot(warm, layout);
        boolean swapped = swapWithRetry(warm, layout);
        check(swapped, "basic swap failed");
        assertSwapped(warm, 12345, layout, true, before, "basic");
        long hotSum = 0;
        for (int i = 0; i < 1_000_000; i++) {
            String s = warm.hello();
            if (!"patched".equals(s)) {
                throw new AssertionError("post-swap hello at " + i + " returned " + s);
            }
            hotSum += s.length();
        }
        check(hotSum == 1_000_000L * 7L, "hot loop sum mismatch");
        System.out.println("BASIC_SWAP_OK calls=1000000 hello=" + warm.hello() + " x=" + warm.x()
                + " class=" + warm.getClass().getName() + " extra=" + ((Extra) warm).extra());

        // Special case a: monitor held lightly / inflated during swap.
        testSynchronizedDuringSwap(layout, shadowClass, false);
        testSynchronizedDuringSwap(layout, shadowClass, true);
        // Special case b: identityHashCode written before swap.
        testHashBeforeSwap(layout, shadowClass);
        // Special case c: multiple GCs after swap.
        testGcAfterSwap(layout, shadowClass);
        // Special case d: wait/notify on swapped monitor.
        testWaitNotify(layout, shadowClass);
        // Special case e: HashMap key across swap and GC.
        testHashMap(layout, shadowClass);
        // ZGC concurrent stress rounds: young and promoted/old.
        StressStats young = runStressRound("young", layout, shadowClass, false);
        StressStats old = runStressRound("old", layout, shadowClass, true);

        System.out.println("POC_PASS layout=" + layout
                + " basic=ok stressYoung=" + young
                + " stressOld=" + old);
    }

    // ------------------------------------------------------------------
    // Layout / size checks
    // ------------------------------------------------------------------

    private static void checkLayoutAndSize(Target target, Object shadowSample, Class<?> shadowClass,
                                           Instrumentation inst) throws Exception {
        Field fx = Target.class.getDeclaredField("x");
        Field ft = Target.class.getDeclaredField("touch");
        long xOff = U.objectFieldOffset(fx);
        long touchOff = U.objectFieldOffset(ft);
        long targetSize = inst.getObjectSize(target);
        long shadowSize = inst.getObjectSize(shadowSample);
        int shadowDeclaredFields = shadowClass.getDeclaredFields().length;
        check(shadowSize == targetSize, "instance size mismatch: target=" + targetSize
                + " shadow=" + shadowSize);
        check(shadowDeclaredFields == 0, "Shadow declares " + shadowDeclaredFields + " fields");
        long headerSize = Math.min(xOff, touchOff);
        long maxFieldEnd = Math.max(xOff + 4, touchOff + 4);
        check(headerSize >= 8 && (headerSize == 8 || headerSize == 12 || headerSize == 16),
                "unexpected first-field offset " + headerSize);
        check(targetSize >= maxFieldEnd, "object size " + targetSize + " < field end " + maxFieldEnd);
        // Verify the inherited field is writable/readable at the same offset on the shadow sample.
        U.putInt(shadowSample, xOff, 777);
        check(U.getInt(shadowSample, xOff) == 777, "shadow field offset read/write failed");
        U.putInt(shadowSample, xOff, 0);
        System.out.println("SIZE_CHECK targetSize=" + targetSize + " shadowSize=" + shadowSize
                + " xOff=" + xOff + " touchOff=" + touchOff
                + " headerSize=" + headerSize + " maxFieldEnd=" + maxFieldEnd
                + " shadowDeclaredFields=" + shadowDeclaredFields);
    }

    private static Layout probeLayout(Class<?> shadowClass) throws Exception {
        Object targetClean = U.allocateInstance(Target.class);
        Object shadowClean = U.allocateInstance(shadowClass);
        Object targetClean2 = U.allocateInstance(Target.class);
        long targetHeader0 = U.getLong(targetClean, 0L);
        long shadowHeader0 = U.getLong(shadowClean, 0L);
        long targetHeader0b = U.getLong(targetClean2, 0L);
        check(targetHeader0 == targetHeader0b, "same-class clean headers differ: 0x"
                + Long.toHexString(targetHeader0) + " vs 0x" + Long.toHexString(targetHeader0b));

        boolean compact = targetHeader0 != shadowHeader0;
        if (compact) {
            // Clean headers from many classes to find the klass bit range empirically.
            List<Long> headers = new ArrayList<>();
            headers.add(targetHeader0);
            headers.add(shadowHeader0);
            headers.add(U.getLong(new Object(), 0L));
            headers.add(U.getLong(new int[0], 0L));
            headers.add(U.getLong(new long[0], 0L));
            headers.add(U.getLong(new Object[0], 0L));
            headers.add(U.getLong(new Probe00[0], 0L));
            Class<?>[] probes = {Probe00.class, Probe01.class, Probe02.class, Probe03.class,
                    Probe04.class, Probe05.class, Probe06.class, Probe07.class,
                    Probe08.class, Probe09.class, Probe10.class, Probe11.class,
                    Probe12.class, Probe13.class, Probe14.class, Probe15.class};
            for (Class<?> probe : probes) {
                headers.add(U.getLong(U.allocateInstance(probe), 0L));
            }
            long varying = 0;
            for (int i = 0; i < headers.size(); i++) {
                for (int j = i + 1; j < headers.size(); j++) {
                    varying |= headers.get(i) ^ headers.get(j);
                }
            }
            check(varying != 0, "no class-dependent bits found in compact headers");
            int minBit = Long.numberOfTrailingZeros(varying);
            check(minBit > 0 && minBit < 63, "invalid compact klass shift " + minBit);
            long mask = -1L << minBit; // top contiguous bitfield containing all experimentally varying class bits
            // Validate: identity hash must not touch klass bits.
            Object hashSample = U.allocateInstance(Target.class);
            long hClean = U.getLong(hashSample, 0L);
            int hash = System.identityHashCode(hashSample);
            long hHashed = U.getLong(hashSample, 0L);
            check((hHashed ^ hClean) != 0 || hash == 0, "identity hash did not change sample header");
            check(((hHashed ^ hClean) & mask) == 0, "identity hash changed bits inside klass mask 0x"
                    + Long.toHexString(mask));
            // Validate: lock state must not touch klass bits.
            Object lockSample = U.allocateInstance(Target.class);
            long lockClean = U.getLong(lockSample, 0L);
            long lockInside;
            synchronized (lockSample) {
                lockInside = U.getLong(lockSample, 0L);
            }
            long lockAfter = U.getLong(lockSample, 0L);
            check(((lockInside ^ lockClean) & mask) == 0, "lock changed bits inside klass mask");
            check(((lockAfter ^ lockClean) & mask) == 0, "unlock changed bits inside klass mask");

            long targetBits = targetHeader0 & mask;
            long shadowBits = shadowHeader0 & mask;
            check(targetBits != shadowBits, "target and shadow klass bits are identical");
            // Print variation evidence in the log.
            List<Integer> varyingBits = new ArrayList<>();
            for (int bit = 0; bit < 64; bit++) {
                if (((varying >>> bit) & 1L) != 0) {
                    varyingBits.add(bit);
                }
            }
            System.out.println("MASK_PROBE compact samples=" + headers.size()
                    + " varyingBits=" + varyingBits
                    + " minBit=" + minBit + " width=" + (64 - minBit)
                    + " mask=0x" + Long.toHexString(mask)
                    + " hashDelta=0x" + Long.toHexString(hHashed ^ hClean)
                    + " lockDelta=0x" + Long.toHexString(lockInside ^ lockClean));
            return new Layout(true, 0, 8, minBit, mask, targetBits, shadowBits, shadowClass);
        } else {
            // Non-compact: mark word is at offset 0; klass word is at offset 8.
            Field fx = Target.class.getDeclaredField("x");
            Field ft = Target.class.getDeclaredField("touch");
            long minField = Math.min(U.objectFieldOffset(fx), U.objectFieldOffset(ft));
            check(targetHeader0 == shadowHeader0, "noncompact mark words differ");
            long headerSize = minField; // both fields are 4-byte ints; first field starts after header
            int klassWordSize = (int) (headerSize - 8);
            check(klassWordSize == 4 || klassWordSize == 8, "unexpected klass word size " + klassWordSize);
            long targetKlass = readKlassRaw(targetClean, klassWordSize);
            long shadowKlass = readKlassRaw(shadowClean, klassWordSize);
            check(targetKlass != shadowKlass, "noncompact target/shadow klass words are identical");
            // Validate hash/lock live in mark word, not klass word.
            Object hashSample = U.allocateInstance(Target.class);
            long markClean = U.getLong(hashSample, 0L);
            long klassClean = readKlassRaw(hashSample, klassWordSize);
            int hash = System.identityHashCode(hashSample);
            long markHashed = U.getLong(hashSample, 0L);
            check((markHashed ^ markClean) != 0 || hash == 0, "identity hash did not change mark word");
            check(readKlassRaw(hashSample, klassWordSize) == klassClean, "hash changed klass word");
            Object lockSample = U.allocateInstance(Target.class);
            long lockKlass = readKlassRaw(lockSample, klassWordSize);
            synchronized (lockSample) {
                check(readKlassRaw(lockSample, klassWordSize) == lockKlass, "lock changed klass word");
            }
            check(readKlassRaw(lockSample, klassWordSize) == lockKlass, "unlock changed klass word");
            long mask = klassWordSize == 4 ? 0xffffffffL : -1L;
            System.out.println("MASK_PROBE noncompact samples=2 headerSize=" + headerSize
                    + " klassOffset=8 klassWordSize=" + klassWordSize
                    + " mask=0x" + Long.toHexString(mask)
                    + " markDelta(hash)=0x" + Long.toHexString(markHashed ^ markClean));
            return new Layout(false, 8, klassWordSize, 0, mask, targetKlass, shadowKlass, shadowClass);
        }
    }

    private static long readKlassRaw(Object obj, int klassWordSize) {
        if (klassWordSize == 4) {
            return U.getInt(obj, 8L) & 0xffffffffL;
        }
        return U.getLong(obj, 8L);
    }

    private static Snapshot snapshot(Object obj, Layout layout) {
        if (layout.compact) {
            return new Snapshot(U.getLong(obj, 0L), 0L);
        }
        return new Snapshot(U.getLong(obj, 0L), readKlassRaw(obj, layout.klassWordSize));
    }

    // ------------------------------------------------------------------
    // Reference barrier and swap
    // ------------------------------------------------------------------

    private static final class RefHolder {
        static volatile Object ref;
    }

    /** Reads the reference through a volatile field so a ZGC load barrier is applied. */
    private static Object throughBarrier(Object obj) {
        RefHolder.ref = obj;
        return RefHolder.ref;
    }

    private static boolean swapWithRetry(Object input, Layout layout) {
        Object obj = throughBarrier(input);
        for (int attempt = 0; attempt < 64; attempt++) {
            if (layout.compact) {
                long current = U.getLong(obj, 0L);
                long desired = (current & ~layout.mask) | (layout.shadowKlassBits & layout.mask);
                if (U.compareAndSetLong(obj, 0L, current, desired)) {
                    long readback = U.getLong(obj, 0L);
                    if ((readback & layout.mask) == (layout.shadowKlassBits & layout.mask)) {
                        return true;
                    }
                }
            } else if (layout.klassWordSize == 4) {
                int current = U.getInt(obj, 8L);
                int desired = (int) layout.shadowKlassBits;
                if (U.compareAndSetInt(obj, 8L, current, desired)) {
                    if ((U.getInt(obj, 8L) & 0xffffffffL) == (layout.shadowKlassBits & 0xffffffffL)) {
                        return true;
                    }
                }
            } else {
                long current = U.getLong(obj, 8L);
                long desired = layout.shadowKlassBits;
                if (U.compareAndSetLong(obj, 8L, current, desired)) {
                    if (U.getLong(obj, 8L) == desired) {
                        return true;
                    }
                }
            }
            Thread.yield();
        }
        return false;
    }

    private static void assertSwapped(Object obj, int expectedX, Layout layout,
                                      boolean checkNonKlassUnchanged, Snapshot before, String label) {
        Object ref = throughBarrier(obj);
        Snapshot after = snapshot(ref, layout);
        check((after.klassWord & layout.mask) == (layout.shadowKlassBits & layout.mask)
                        || (layout.compact && (after.word0 & layout.mask) == (layout.shadowKlassBits & layout.mask)),
                label + ": klass bits were not swapped");
        if (checkNonKlassUnchanged) {
            if (layout.compact) {
                check((after.word0 & ~layout.mask) == (before.word0 & ~layout.mask),
                        label + ": non-klass header bits changed: before=0x"
                                + Long.toHexString(before.word0) + " after=0x"
                                + Long.toHexString(after.word0));
            } else {
                check(after.word0 == before.word0, label + ": mark word changed: before=0x"
                        + Long.toHexString(before.word0) + " after=0x" + Long.toHexString(after.word0));
            }
        }
        check(ref.getClass() == layout.shadowClass, label + ": getClass()=" + ref.getClass());
        check(((Target) ref).x == expectedX, label + ": x=" + ((Target) ref).x + " expected=" + expectedX);
        check("patched".equals(((Target) ref).hello()), label + ": hello=" + ((Target) ref).hello());
        check(ref instanceof Extra, label + ": instanceof Extra false");
        Extra extra = (Extra) ref;
        check("extra".equals(extra.extra()), label + ": extra()=" + extra.extra());
        check(extra.extraValue() == 42, label + ": extraValue()=" + extra.extraValue());
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static byte[] readResource(String name) throws Exception {
        try (InputStream in = PocMain.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("resource not found: " + name);
            }
            return in.readAllBytes();
        }
    }

    // ------------------------------------------------------------------
    // Special cases
    // ------------------------------------------------------------------

    private static void testSynchronizedDuringSwap(Layout layout, Class<?> shadowClass, boolean heavy)
            throws Exception {
        Target t = new Target(heavy ? 81 : 80);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> err = new AtomicReference<>();
        Thread holder = new Thread(() -> {
            synchronized (t) {
                locked.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "poc-holder");
        holder.start();
        check(locked.await(2, java.util.concurrent.TimeUnit.SECONDS), "holder did not acquire monitor");

        Thread contender = null;
        boolean blockedObserved = false;
        if (heavy) {
            CountDownLatch started = new CountDownLatch(1);
            contender = new Thread(() -> {
                started.countDown();
                synchronized (t) {
                    // acquired after holder releases; forces monitor contention/inflation
                }
            }, "poc-contender");
            contender.start();
            check(started.await(2, java.util.concurrent.TimeUnit.SECONDS), "contender did not start");
            long end = System.nanoTime() + 2_000_000_000L;
            while (System.nanoTime() < end && contender.getState() != Thread.State.BLOCKED) {
                Thread.sleep(1);
            }
            blockedObserved = contender.getState() == Thread.State.BLOCKED;
            Thread.sleep(50); // let the VM inflate the contended monitor
        }

        Object ref = throughBarrier(t);
        Snapshot before = snapshot(ref, layout);
        boolean ok = swapWithRetry(ref, layout);
        Snapshot after = snapshot(ref, layout);
        check(ok, "swap failed while monitor held (heavy=" + heavy + ")");
        assertSwapped(ref, heavy ? 81 : 80, layout, true, before,
                heavy ? "sync-heavy-during-swap" : "sync-light-during-swap");

        release.countDown();
        holder.join(3000);
        check(!holder.isAlive(), "holder did not exit");
        if (contender != null) {
            contender.join(3000);
            check(!contender.isAlive(), "contender did not exit");
        }
        check(err.get() == null, "monitor thread error: " + err.get());
        assertSwapped(t, heavy ? 81 : 80, layout, false, null,
                heavy ? "sync-heavy-after-release" : "sync-light-after-release");
        System.out.println("SYNC_CASE mode=" + (heavy ? "heavy" : "light")
                + " blockedObserved=" + blockedObserved
                + " lockWordBefore=0x" + Long.toHexString(layout.compact ? before.word0 : before.word0)
                + " lockWordAfter=0x" + Long.toHexString(layout.compact ? after.word0 : after.word0)
                + " class=" + t.getClass().getName());
    }

    private static void testHashBeforeSwap(Layout layout, Class<?> shadowClass) {
        Target t = new Target(20);
        int hash = System.identityHashCode(t);
        Snapshot before = snapshot(t, layout);
        check(swapWithRetry(t, layout), "hash swap failed");
        assertSwapped(t, 20, layout, true, before, "hash-before-swap");
        check(System.identityHashCode(t) == hash, "identityHashCode changed after swap: "
                + Integer.toHexString(hash) + " -> " + Integer.toHexString(System.identityHashCode(t)));
        System.out.println("HASH_CASE hash=0x" + Integer.toHexString(hash)
                + " headerBefore=0x" + Long.toHexString(before.word0)
                + " headerAfter=0x" + Long.toHexString(snapshot(t, layout).word0)
                + " class=" + t.getClass().getName());
    }

    private static void testGcAfterSwap(Layout layout, Class<?> shadowClass) throws Exception {
        Target t = new Target(30);
        int hash = System.identityHashCode(t);
        Snapshot before = snapshot(t, layout);
        check(swapWithRetry(t, layout), "gc swap failed");
        assertSwapped(t, 30, layout, true, before, "gc-initial");
        long gc0 = gcCount();
        forceGcCycles(4);
        long gc1 = waitForGcAbove(gc0, 3000);
        check(gc1 > gc0, "no GC cycle observed: before=" + gc0 + " after=" + gc1);
        assertSwapped(t, 30, layout, false, null, "gc-after");
        check(System.identityHashCode(t) == hash, "identityHashCode changed across GC");
        System.out.println("GC_CASE gcBefore=" + gc0 + " gcAfter=" + gc1
                + " class=" + t.getClass().getName() + " hash=0x" + Integer.toHexString(hash));
    }

    private static void testWaitNotify(Layout layout, Class<?> shadowClass) throws Exception {
        Target t = new Target(60);
        Snapshot before = snapshot(t, layout);
        check(swapWithRetry(t, layout), "wait/notify swap failed");
        assertSwapped(t, 60, layout, true, before, "wait-notify-initial");
        CountDownLatch entered = new CountDownLatch(1);
        AtomicReference<Throwable> err = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            synchronized (t) {
                entered.countDown();
                try {
                    t.wait(5000);
                } catch (Throwable e) {
                    err.set(e);
                }
            }
        }, "poc-waiter");
        waiter.start();
        check(entered.await(2, java.util.concurrent.TimeUnit.SECONDS), "waiter did not enter");
        long end = System.nanoTime() + 2_000_000_000L;
        while (System.nanoTime() < end
                && waiter.getState() != Thread.State.WAITING
                && waiter.getState() != Thread.State.TIMED_WAITING) {
            Thread.sleep(1);
        }
        synchronized (t) {
            t.notifyAll();
        }
        waiter.join(3000);
        check(!waiter.isAlive(), "waiter did not wake after notify");
        check(err.get() == null, "wait/notify error: " + err.get());
        assertSwapped(t, 60, layout, false, null, "wait-notify-after");
        System.out.println("WAIT_NOTIFY_CASE ok class=" + t.getClass().getName());
    }

    private static void testHashMap(Layout layout, Class<?> shadowClass) throws Exception {
        Target t = new Target(50);
        int hash = System.identityHashCode(t);
        Map<Object, String> beforeMap = new HashMap<>();
        beforeMap.put(t, "value-1");
        Snapshot before = snapshot(t, layout);
        check(swapWithRetry(t, layout), "hashmap swap failed");
        assertSwapped(t, 50, layout, true, before, "hashmap-initial");
        check("value-1".equals(beforeMap.get(t)), "HashMap lookup before-swap key failed");
        Map<Object, String> afterMap = new HashMap<>();
        afterMap.put(t, "value-2");
        long gc0 = gcCount();
        forceGcCycles(3);
        long gc1 = waitForGcAbove(gc0, 3000);
        check(gc1 > gc0, "no GC during hashmap test");
        check("value-1".equals(beforeMap.get(t)), "HashMap before-map lost after GC");
        check("value-2".equals(afterMap.get(t)), "HashMap after-map lost after GC");
        check(System.identityHashCode(t) == hash, "identityHashCode changed in hashmap test");
        assertSwapped(t, 50, layout, false, null, "hashmap-after-gc");
        System.out.println("HASHMAP_CASE hash=0x" + Integer.toHexString(hash)
                + " gc=" + gc0 + "->" + gc1 + " class=" + t.getClass().getName());
    }

    // ------------------------------------------------------------------
    // ZGC / concurrent stress
    // ------------------------------------------------------------------

    private static StressStats runStressRound(String roundName, Layout layout, Class<?> shadowClass,
                                               boolean promoteFirst) throws Exception {
        final int objectCount = 1500;
        Target[] objects = new Target[objectCount];
        int[] expectedX = new int[objectCount];
        int[] hashes = new int[objectCount];
        for (int i = 0; i < objectCount; i++) {
            int x = 1000 + i;
            objects[i] = new Target(x);
            expectedX[i] = x;
        }
        long gcBefore = gcCount();
        if (promoteFirst) {
            // Keep the objects live across several allocations + GCs to promote them.
            forceGcCycles(4);
            waitForGcAbove(gcBefore, 3000);
        }
        long gcAfterPromote = gcCount();
        for (int i = 0; i < objectCount; i++) {
            hashes[i] = System.identityHashCode(objects[i]);
        }

        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicLong allocated = new AtomicLong();
        AtomicReference<Throwable> workerError = new AtomicReference<>();

        Thread allocator = new Thread(() -> {
            long iter = 0;
            while (!stop.get()) {
                try {
                    byte[] junk = new byte[32 * 1024];
                    junk[(int) (iter++ & (junk.length - 1))] = (byte) iter;
                    garbageSink = junk;
                    allocated.addAndGet(junk.length);
                    if ((iter & 7) == 0) {
                        Thread.sleep(1);
                    }
                } catch (OutOfMemoryError e) {
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "poc-alloc-" + roundName);
        allocator.setDaemon(true);
        allocator.start();

        Thread[] workers = new Thread[2];
        for (int w = 0; w < workers.length; w++) {
            final int workerId = w;
            workers[w] = new Thread(() -> {
                long iter = 0;
                while (!stop.get() && workerError.get() == null) {
                    int idx = (int) ((iter++ * 31L + workerId * 17L) % objectCount);
                    Target obj = objects[idx];
                    try {
                        if (obj.x != expectedX[idx]) {
                            throw new AssertionError("concurrent x mismatch idx=" + idx
                                    + " got=" + obj.x + " expected=" + expectedX[idx]);
                        }
                        String h = obj.hello();
                        if (h == null || !("original".equals(h) || "patched".equals(h))) {
                            throw new AssertionError("unexpected hello during concurrent stress: " + h);
                        }
                        obj.touch = obj.touch + 1;
                        if ((iter & 7) == 0) {
                            synchronized (obj) {
                                obj.touch = obj.touch + 1;
                            }
                        }
                    } catch (Throwable t) {
                        workerError.compareAndSet(null, t);
                    }
                }
            }, "poc-worker-" + roundName + "-" + w);
            workers[w].setDaemon(true);
            workers[w].start();
        }

        int swapFail = 0;
        int immediateClassFail = 0;
        for (int i = 0; i < objectCount; i++) {
            if ((i & 31) == 0) {
                Thread.yield();
            }
            Object ref = throughBarrier(objects[i]);
            if (!swapWithRetry(ref, layout)) {
                swapFail++;
                continue;
            }
            Object checkRef = throughBarrier(ref);
            if (checkRef.getClass() != shadowClass) {
                immediateClassFail++;
            }
        }

        long gcWaitBefore = gcCount();
        for (int k = 0; k < 5; k++) {
            System.gc();
            Thread.sleep(50);
        }
        long gcAfter = waitForGcAbove(gcWaitBefore, 3000);

        int revertedToTarget = 0;
        int notShadow = 0;
        int xBad = 0;
        int helloBad = 0;
        int extraBad = 0;
        int hashBad = 0;
        for (int i = 0; i < objectCount; i++) {
            Object obj = throughBarrier(objects[i]);
            Class<?> clazz = obj.getClass();
            if (clazz == Target.class) {
                revertedToTarget++;
            }
            if (clazz != shadowClass) {
                notShadow++;
            }
            Target target = (Target) obj;
            if (target.x != expectedX[i]) {
                xBad++;
            }
            if (!"patched".equals(target.hello())) {
                helloBad++;
            }
            if (!(obj instanceof Extra)) {
                extraBad++;
            } else {
                Extra extra = (Extra) obj;
                if (!"extra".equals(extra.extra()) || extra.extraValue() != 42) {
                    extraBad++;
                }
            }
            if (System.identityHashCode(obj) != hashes[i]) {
                hashBad++;
            }
        }

        stop.set(true);
        allocator.join(3000);
        for (Thread worker : workers) {
            worker.join(3000);
        }
        int workerErrors = workerError.get() == null ? 0 : 1;
        StressStats stats = new StressStats(roundName, objectCount, swapFail, immediateClassFail,
                revertedToTarget, notShadow, xBad, helloBad, extraBad, hashBad, workerErrors,
                promoteFirst ? gcBefore : gcWaitBefore, gcAfter, allocated.get() / (1024 * 1024));
        System.out.println("STRESS_ROUND " + stats
                + " promoteGc=" + gcBefore + "->" + gcAfterPromote
                + " allocatedMb=" + stats.allocatedMb());
        if (workerError.get() != null) {
            workerError.get().printStackTrace(System.out);
        }
        check(swapFail == 0, "stress " + roundName + ": swapFail=" + swapFail);
        check(immediateClassFail == 0, "stress " + roundName + ": immediateClassFail=" + immediateClassFail);
        check(revertedToTarget == 0, "stress " + roundName + ": silent loss revertedToTarget=" + revertedToTarget);
        check(notShadow == 0, "stress " + roundName + ": notShadow=" + notShadow);
        check(xBad == 0, "stress " + roundName + ": xBad=" + xBad);
        check(helloBad == 0, "stress " + roundName + ": helloBad=" + helloBad);
        check(extraBad == 0, "stress " + roundName + ": extraBad=" + extraBad);
        check(hashBad == 0, "stress " + roundName + ": hashBad=" + hashBad);
        check(workerErrors == 0, "stress " + roundName + ": worker error");
        check(gcAfter > gcWaitBefore, "stress " + roundName + ": no GC cycle observed");
        return stats;
    }

    // ------------------------------------------------------------------
    // GC helpers
    // ------------------------------------------------------------------

    private static long gcCount() {
        long total = 0;
        for (var bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = bean.getCollectionCount();
            if (c > 0) {
                total += c;
            }
        }
        return total;
    }

    private static void forceGcCycles(int cycles) throws Exception {
        for (int i = 0; i < cycles; i++) {
            for (int j = 0; j < 4; j++) {
                byte[] junk = new byte[256 * 1024];
                junk[0] = (byte) (i + j);
                garbageSink = junk;
            }
            System.gc();
            Thread.sleep(30);
        }
    }

    private static long waitForGcAbove(long before, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        long now = gcCount();
        while (now <= before && System.currentTimeMillis() < end) {
            Thread.sleep(20);
            now = gcCount();
        }
        return now;
    }
}
