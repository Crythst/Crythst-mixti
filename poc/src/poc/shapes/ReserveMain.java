package poc.shapes;

import io.mikaple.mixti.shadow.DirectFieldMode;
import io.mikaple.mixti.shadow.ModeSelector;
import jdk.internal.misc.Unsafe;
import poc.Extra;
import poc.KlassSwap;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Load-time reserved $mixti_ext field test under ZGC stress/ZVerify. */
public final class ReserveMain {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static volatile Object garbageSink;

    private record FieldSnap(String name, boolean reference, Object value) {
    }

    private ReserveMain() {
    }

    public static void main(String[] args) throws Exception {
        int count = args.length > 0 ? Integer.parseInt(args[0]) : 50;
        Instrumentation inst = (Instrumentation) System.getProperties().get("poc.instrumentation");
        check(inst != null, "missing Instrumentation property (run with ReserveAgent)");
        System.out.println("RESERVE_JDK=" + System.getProperty("java.version")
                + " ARGS=" + String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
        Class<?> target = Class.forName("poc.shapes.ReserveTarget");
        Field reserved = target.getDeclaredField("$mixti_ext");
        check(!Modifier.isStatic(reserved.getModifiers())
                        && reserved.getType() == Object.class,
                "$mixti_ext field missing or wrong shape: " + reserved);
        long fieldOffset = U.objectFieldOffset(reserved);
        byte[] shadowBytes = readResource("/poc/shapes/ReserveTargetShadow.class");
        Class<?> shadow = MethodHandles.privateLookupIn(target, MethodHandles.lookup())
                .defineClass(shadowBytes);
        check(shadow.getSuperclass() == target, "shadow superclass mismatch");
        check(shadow.getDeclaredFields().length == 0, "shadow should not declare instance fields");
        System.out.println("RESERVE_FIELD_CHECK declared=" + reserved
                + " fieldOffset=" + fieldOffset
                + " targetSize=" + inst.getObjectSize(target.getConstructor().newInstance())
                + " shadowSize=" + inst.getObjectSize(shadow.getConstructor().newInstance()));

        ModeSelector.Selection selection = ModeSelector.select(target, shadow, inst);
        System.out.println("RESERVE_SELECT selected=" + selection.selected()
                + " log=" + selection.logMessage());
        check("direct-field".equals(selection.selected()), "expected direct-field, got " + selection.selected());
        DirectFieldMode direct = (DirectFieldMode) selection.mode();
        KlassSwap swap = KlassSwap.create();

        // Basic object swap + direct field + GC.
        Object basic = target.getConstructor().newInstance();
        List<FieldSnap> basicBefore = setAndSnapshot(basic);
        int basicHash = System.identityHashCode(basic);
        long sizeBefore = inst.getObjectSize(basic);
        check(U.getReference(basic, fieldOffset) == null, "reserved field not null before use");
        check(swap.swap(basic, shadow), "basic swap failed");
        check(inst.getObjectSize(basic) == sizeBefore, "basic size changed");
        assertFieldsEqual(basic, basicBefore, "basic");
        check("patched".equals(callHello(target, basic)), "basic hello not patched");
        check(basic instanceof Extra && "extra".equals(((Extra) basic).extra()), "basic Extra failed");
        check(System.identityHashCode(basic) == basicHash, "basic hash changed");
        Object payload = new Object();
        WeakReference<Object> weakPayload = new WeakReference<>(payload);
        direct.set(basic, "reserve", "v", payload);
        check(direct.get(basic, "reserve", "v") == payload, "basic direct get mismatch");
        check(U.getReference(basic, fieldOffset) != null, "$mixti_ext field null after set");
        payload = null;
        forceGcCycles(2);
        check(weakPayload.get() != null, "basic payload collected");
        check(direct.get(basic, "reserve", "v") == weakPayload.get(), "basic direct identity changed");
        direct.set(basic, "reserve", "v", "rewritten");
        check("rewritten".equals(direct.get(basic, "reserve", "v")), "basic direct rewrite failed");
        assertFieldsEqual(basic, basicBefore, "basic-after-gc");
        check(System.identityHashCode(basic) == basicHash, "basic hash changed after GC");
        System.out.println("RESERVE_BASIC targetSize=" + sizeBefore + " fieldOffset=" + fieldOffset
                + " getObjectSizeAfter=" + inst.getObjectSize(basic) + " hash=" + basicHash);

        runStress(target, shadow, direct, swap, inst, count, false);
        runStress(target, shadow, direct, swap, inst, count, true);
        System.out.println("RESERVE_PASS");
    }

    private static void runStress(Class<?> target, Class<?> shadow, DirectFieldMode direct,
                                  KlassSwap swap, Instrumentation inst, int count, boolean oldDirect)
            throws Exception {
        Object[] objects = new Object[count];
        List<List<FieldSnap>> snapshots = new ArrayList<>(count);
        int[] hashes = new int[count];
        for (int i = 0; i < count; i++) {
            Object obj = target.getConstructor().newInstance();
            snapshots.add(setAndSnapshot(obj));
            objects[i] = obj;
            hashes[i] = System.identityHashCode(obj);
        }
        long gc0 = gcCount();
        long minor0 = minorGcCount();
        long promoteGc = gc0;
        long promoteMinor = minor0;
        if (oldDirect) {
            // The load-time reserved field exists while the objects are Target; promote
            // them as Target first, then swap the old objects to Shadow (same layout).
            forceGcCycles(4);
            triggerMinorCycles(8, 3000);
            promoteGc = gcCount();
            promoteMinor = minorGcCount();
            for (Object o : objects) {
                check(o.getClass() == target, "promotion changed class");
            }
        }
        AtomicBoolean stop = new AtomicBoolean();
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
                    if ((iter & 255) == 0) Thread.yield();
                } catch (OutOfMemoryError e) {
                    Thread.yield();
                }
            }
        }, "reserve-alloc");
        allocator.setDaemon(true);
        allocator.start();
        java.lang.reflect.Method hello = target.getMethod("hello");
        List<FieldAccess> accesses = collectFieldAccesses(target);
        Thread[] workers = new Thread[2];
        for (int w = 0; w < workers.length; w++) {
            final int wid = w;
            workers[w] = new Thread(() -> {
                long iter = 0;
                while (!stop.get() && workerError.get() == null) {
                    int idx = (int) ((iter++ * 31L + wid * 17L) % count);
                    Object obj = objects[idx];
                    try {
                        Object h = hello.invoke(obj);
                        if (!("original".equals(h) || "patched".equals(h))) {
                            throw new AssertionError("unexpected hello " + h);
                        }
                        for (FieldAccess fa : accesses) fa.read(obj);
                        if ((iter & 7) == 0) {
                            synchronized (obj) { }
                        }
                    } catch (Throwable t) {
                        workerError.compareAndSet(null, t);
                    }
                }
            }, "reserve-worker-" + wid);
            workers[w].setDaemon(true);
            workers[w].start();
        }
        int swapFail = 0;
        int immediateClassFail = 0;
        int fieldNullBeforeFail = 0;
        WeakReference<Object>[] weakPayloads = newWeakRefArray(count);
        long fieldOffset = U.objectFieldOffset(target.getDeclaredField("$mixti_ext"));
        for (int i = 0; i < count; i++) {
            Object ref = objects[i];
            if (U.getReference(ref, fieldOffset) != null) {
                fieldNullBeforeFail++;
                severe("reserved field not null before set at " + i);
            }
            if (!swap.swap(ref, shadow)) {
                swapFail++;
                continue;
            }
            if (ref.getClass() != shadow) immediateClassFail++;
            if (U.getReference(ref, fieldOffset) != null) {
                fieldNullBeforeFail++;
                severe("reserved field not null after swap at " + i);
            }
            Object payload = new Object();
            weakPayloads[i] = new WeakReference<>(payload);
            direct.set(ref, "reserve", "v", payload);
            payload = null;
        }
        long minorBefore = minorGcCount();
        long minorDeadline = System.currentTimeMillis() + 3000;
        while (minorGcCount() <= minorBefore && System.currentTimeMillis() < minorDeadline) {
            Thread.sleep(20);
        }
        long minorAfter = minorGcCount();
        long majorBefore = majorGcCount();
        for (int k = 0; k < 4; k++) {
            System.gc();
            Thread.sleep(30);
        }
        long majorAfter = waitForMajorAbove(majorBefore, 3000);
        int reverted = 0;
        int notShadow = 0;
        int sizeBad = 0;
        int fieldBad = 0;
        int helloBad = 0;
        int hashBad = 0;
        int weakBad = 0;
        int valueBad = 0;
        int workerBad = workerError.get() == null ? 0 : 1;
        for (int i = 0; i < count; i++) {
            Object ref = objects[i];
            if (ref.getClass() == target) reverted++;
            if (ref.getClass() != shadow) notShadow++;
            if (inst.getObjectSize(ref) != inst.getObjectSize(target.getConstructor().newInstance())) sizeBad++;
            try {
                assertFieldsEqual(ref, snapshots.get(i), "stress-" + i);
            } catch (AssertionError e) {
                fieldBad++;
            }
            if (!"patched".equals(callHello(target, ref))) helloBad++;
            if (System.identityHashCode(ref) != hashes[i]) hashBad++;
            Object wp = weakPayloadGet(weakPayloads, i);
            Object got = direct.get(ref, "reserve", "v");
            if (wp == null || got != wp) weakBad++;
            if (got == null) {
                valueBad++;
            } else {
                direct.set(ref, "reserve", "v", "rw-" + i);
                if (!("rw-" + i).equals(direct.get(ref, "reserve", "v"))) valueBad++;
            }
        }
        stop.set(true);
        allocator.join(3000);
        for (Thread worker : workers) worker.join(3000);
        if (workerError.get() != null) workerError.get().printStackTrace(System.out);
        StringBuilder sb = new StringBuilder();
        sb.append("RESERVE_STRESS round=").append(oldDirect ? "old-direct" : "young")
                .append(" objects=").append(count)
                .append(" swapFail=").append(swapFail)
                .append(" immediateClassFail=").append(immediateClassFail)
                .append(" fieldNullBeforeFail=").append(fieldNullBeforeFail)
                .append(" revertedToTarget=").append(reverted)
                .append(" notShadow=").append(notShadow)
                .append(" sizeBad=").append(sizeBad)
                .append(" fieldBad=").append(fieldBad)
                .append(" helloBad=").append(helloBad)
                .append(" hashBad=").append(hashBad)
                .append(" weakBad=").append(weakBad)
                .append(" valueBad=").append(valueBad)
                .append(" workerBad=").append(workerBad)
                .append(" gc=").append(gc0).append("->").append(gcCount())
                .append(" promoteGc=").append(gc0).append("->").append(promoteGc)
                .append(" promoteMinor=").append(minor0).append("->").append(promoteMinor)
                .append(" minorGc=").append(promoteMinor).append("->").append(minorAfter)
                .append(" major=").append(majorBefore).append("->").append(majorAfter)
                .append(" allocatedMb=").append(allocated.get() / (1024 * 1024));
        System.out.println(sb);
        if (swapFail > 0 || immediateClassFail > 0 || fieldNullBeforeFail > 0) severe(sb.toString());
        if (reverted > 0 || notShadow > 0) severe("silent loss " + sb);
        if (sizeBad > 0) severe("size changed " + sb);
        if (fieldBad > 0) severe("field corruption " + sb);
        if (helloBad > 0 || hashBad > 0 || weakBad > 0 || valueBad > 0 || workerBad > 0) {
            severe("verification failed " + sb);
        }
    }

    private record FieldAccess(Field field, long offset, Class<?> type) {
        Object read(Object target) {
            if (!type.isPrimitive()) return U.getReference(target, offset);
            if (type == boolean.class) return U.getBoolean(target, offset);
            if (type == byte.class) return U.getByte(target, offset);
            if (type == short.class) return U.getShort(target, offset);
            if (type == char.class) return U.getChar(target, offset);
            if (type == int.class) return U.getInt(target, offset);
            if (type == long.class) return U.getLong(target, offset);
            if (type == float.class) return U.getFloat(target, offset);
            if (type == double.class) return U.getDouble(target, offset);
            throw new IllegalStateException("unsupported " + type);
        }
    }

    private static List<FieldAccess> collectFieldAccesses(Class<?> targetClass) {
        List<FieldAccess> result = new ArrayList<>();
        for (Class<?> c = targetClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getName().equals("$mixti_ext")) continue;
                result.add(new FieldAccess(f, U.objectFieldOffset(f), f.getType()));
            }
        }
        return result;
    }

    private static List<FieldSnap> setAndSnapshot(Object target) {
        List<FieldSnap> snaps = new ArrayList<>();
        int i = 0;
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getName().equals("$mixti_ext")) continue;
                long off = U.objectFieldOffset(f);
                Class<?> t = f.getType();
                Object value;
                boolean ref = !t.isPrimitive();
                if (t == long.class) { value = 1000L + i; U.putLong(target, off, (Long) value); }
                else if (t == int.class) { value = 300 + i; U.putInt(target, off, (Integer) value); }
                else if (t == byte.class) { value = (byte) (7 + i); U.putByte(target, off, (Byte) value); }
                else { value = new Object(); U.putReference(target, off, value); }
                snaps.add(new FieldSnap(f.getName(), ref, value));
                i++;
            }
        }
        return snaps;
    }

    private static void assertFieldsEqual(Object obj, List<FieldSnap> before, String label) {
        Map<String, FieldSnap> byName = new LinkedHashMap<>();
        for (FieldSnap s : before) byName.put(s.name, s);
        int seen = 0;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getName().equals("$mixti_ext")) continue;
                FieldSnap expected = byName.get(f.getName());
                if (expected == null) continue;
                seen++;
                long off = U.objectFieldOffset(f);
                Class<?> t = f.getType();
                Object actual;
                if (t == long.class) actual = U.getLong(obj, off);
                else if (t == int.class) actual = U.getInt(obj, off);
                else if (t == byte.class) actual = U.getByte(obj, off);
                else actual = U.getReference(obj, off);
                if (expected.reference) {
                    if (actual != expected.value) severe(label + ": reference field " + f.getName() + " changed");
                } else if (!expected.value.equals(actual)) {
                    severe(label + ": primitive field " + f.getName() + " changed");
                }
            }
        }
        if (seen != byName.size()) severe(label + ": field count changed");
    }

    private static Object callHello(Class<?> target, Object obj) throws Exception {
        return target.getMethod("hello").invoke(obj);
    }

    private static void severe(String message) {
        String text = "SEVERE_DEFECT reserve: " + message;
        System.out.println(text);
        System.out.flush();
        throw new AssertionError(text);
    }

    private static void check(boolean cond, String message) {
        if (!cond) severe(message);
    }

    private static byte[] readResource(String name) throws Exception {
        try (InputStream in = ReserveMain.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("resource not found " + name);
            return in.readAllBytes();
        }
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

    private static void triggerMinorCycles(int targetDelta, long timeoutMs) throws Exception {
        long startMinor = minorGcCount();
        AtomicBoolean stop = new AtomicBoolean();
        Thread t = new Thread(() -> {
            long i = 0;
            while (!stop.get()) {
                try {
                    byte[] b = new byte[32 * 1024];
                    b[(int) (i++ & (b.length - 1))] = (byte) i;
                    garbageSink = b;
                    if ((i & 255) == 0) Thread.yield();
                } catch (OutOfMemoryError e) {
                    Thread.yield();
                }
            }
        }, "reserve-promote-alloc");
        t.setDaemon(true);
        t.start();
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (minorGcCount() < startMinor + targetDelta && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        stop.set(true);
        t.join(3000);
    }

    private static long gcCount() {
        long total = 0;
        for (var bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = bean.getCollectionCount();
            if (c > 0) total += c;
        }
        return total;
    }

    private static long minorGcCount() {
        long total = 0;
        for (var bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            String n = bean.getName().toLowerCase();
            if (n.contains("young") || n.contains("minor") || n.contains("scavenge") || n.contains("copy")) {
                long c = bean.getCollectionCount();
                if (c > 0) total += c;
            }
        }
        return total;
    }

    private static long majorGcCount() {
        long total = 0;
        for (var bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            String n = bean.getName().toLowerCase();
            if (n.contains("major") || n.contains("old") || n.contains("mark")) {
                long c = bean.getCollectionCount();
                if (c > 0) total += c;
            }
        }
        return total;
    }

    private static long waitForMajorAbove(long before, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        long now = majorGcCount();
        while (now <= before && System.currentTimeMillis() < end) {
            Thread.sleep(20);
            now = majorGcCount();
        }
        return now;
    }

    @SuppressWarnings("unchecked")
    private static WeakReference<Object>[] newWeakRefArray(int n) {
        return new WeakReference[n];
    }

    private static Object weakPayloadGet(WeakReference<Object>[] arr, int i) {
        return arr[i] == null ? null : arr[i].get();
    }
}
