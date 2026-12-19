package poc.shapes;

import io.mikaple.mixti.shadow.ExtMode;
import io.mikaple.mixti.shadow.FieldLayoutProbe;
import io.mikaple.mixti.shadow.StorageMode;
import io.mikaple.mixti.shadow.StorageModeSelector;
import jdk.internal.misc.Unsafe;
import poc.Extra;
import poc.KlassSwap;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Stage 2: field-gap probing, ExtMode/SideTableMode selection and slack-slot safety tests. */
public final class Stage2Main {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static volatile Object garbageSink;

    private record Shape(String name, String targetName, String shadowName) {
        String targetSimple() {
            int idx = targetName.lastIndexOf('.');
            return targetName.substring(idx + 1);
        }
        String shadowSimple() {
            int idx = shadowName.lastIndexOf('.');
            return shadowName.substring(idx + 1);
        }
    }

    private record Info(Shape shape, Class<?> targetClass, Class<?> shadowClass, Object shadowSample,
                        FieldLayoutProbe.LayoutInfo layout) {
    }

    private record FieldSnap(String name, boolean reference, Object value) {
    }

    private static final List<Shape> SHAPES = List.of(
            new Shape("all-int", "poc.shapes.AllIntShape", "poc.shapes.AllIntShapeShadow"),
            new Shape("with-long", "poc.shapes.WithLongShape", "poc.shapes.WithLongShapeShadow"),
            new Shape("with-byte", "poc.shapes.WithByteShape", "poc.shapes.WithByteShapeShadow"),
            new Shape("multi-level", "poc.shapes.MultiLevelShape", "poc.shapes.MultiLevelShapeShadow"),
            new Shape("mc-like-24", "poc.shapes.McLikeA2", "poc.shapes.McLikeAShadow"),
            new Shape("mc-like-40", "poc.shapes.McLikeB3", "poc.shapes.McLikeBShadow"),
            new Shape("mc-like-56", "poc.shapes.McLikeC3", "poc.shapes.McLikeCShadow")
    );

    private Stage2Main() {
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "probe";
        int stressObjects = args.length > 1 ? Integer.parseInt(args[1]) : 250;
        Instrumentation inst = (Instrumentation) System.getProperties().get("poc.instrumentation");
        check(inst != null, "missing -javaagent Instrumentation");
        System.out.println("STAGE2_JDK=" + System.getProperty("java.version")
                + " ARGS=" + String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
        List<Info> infos = loadShapes(inst);
        if (mode.equals("probe")) {
            for (Info info : infos) {
                FieldLayoutProbe.LayoutInfo l = info.layout;
                System.out.println("PROBE\t" + info.shape.name + "\t" + l.targetSize() + "\t" + l.shadowSize()
                        + "\t" + l.maxFieldEnd() + "\t" + l.tailSlack() + "\t" + l.refSize() + "\t"
                        + l.extOffset() + "\t" + l.extSize() + "\t" + l.overlapsTargetField() + "\t"
                        + l.sameInstanceSize() + "\t" + l.otherFieldsSameOffsets() + "\t" + l.extInSlack()
                        + "\t" + l.compactHeader() + "\t" + l.reason());
            }
            return;
        }
        if (!mode.equals("safety")) {
            throw new IllegalArgumentException("Unknown mode: " + mode);
        }
        KlassSwap swap = KlassSwap.create();
        System.out.println("STAGE2_SWAP " + swap);
        boolean anyExt = false;
        for (Info info : infos) {
            StorageModeSelector.Selection selection = StorageModeSelector.select(
                    info.targetClass, info.shadowClass, inst);
            StorageMode real = selection.mode();
            FieldLayoutProbe.LayoutInfo layout = selection.layout();
            System.out.println("SELECT\t" + info.shape.name + "\t" + real.name() + "\t"
                    + selection.reason() + "\t" + layout.describe() + "\tlog=" + selection.logMessage());
            if (!(real instanceof ExtMode)) {
                testSideTableFallback(info);
                continue;
            }
            anyExt = true;
            runExtSafety(info, layout, (ExtMode) real, swap, inst, stressObjects);
        }
        System.out.println("STAGE2_SAFETY_PASS anyExt=" + anyExt);
    }

    private static List<Info> loadShapes(Instrumentation inst) throws Exception {
        List<Info> infos = new ArrayList<>();
        for (Shape shape : SHAPES) {
            Class<?> targetClass = Class.forName(shape.targetName);
            byte[] bytes = readResource("/poc/shapes/" + shape.shadowSimple() + ".class");
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(targetClass, MethodHandles.lookup());
            Class<?> shadowClass = lookup.defineClass(bytes);
            check(shadowClass.getName().equals(shape.shadowName), "shadow name mismatch " + shadowClass.getName());
            check(shadowClass.getClassLoader() == targetClass.getClassLoader(), "loader mismatch");
            check(shadowClass.getSuperclass() == targetClass, "superclass mismatch");
            Object shadowSample = U.allocateInstance(shadowClass);
            FieldLayoutProbe.LayoutInfo layout = FieldLayoutProbe.probe(
                    targetClass, shadowClass, inst);
            infos.add(new Info(shape, targetClass, shadowClass, shadowSample, layout));
        }
        return infos;
    }

    private static void testSideTableFallback(Info info) throws Exception {
        Object target = info.targetClass.getConstructor().newInstance();
        StorageMode side = io.mikaple.mixti.shadow.SideTableMode.INSTANCE;
        Object payload = new Object();
        side.set(target, "stage2", "fallback", payload);
        check(side.get(target, "stage2", "fallback") == payload, "side-table fallback read/write failed");
        System.out.println("SAFETY_FALLBACK shape=" + info.shape.name
                + " mode=side-table expected=true reason=" + info.layout.reason());
    }

    private static void runExtSafety(Info info, FieldLayoutProbe.LayoutInfo layout, ExtMode ext,
                                     KlassSwap swap, Instrumentation inst, int objectCount) throws Exception {
        // Basic one-object swap and assertions.
        Object basic = info.targetClass.getConstructor().newInstance();
        List<FieldSnap> basicBefore = setAndSnapshot(basic, 17);
        int basicHash = System.identityHashCode(basic);
        long sizeBefore = inst.getObjectSize(basic);
        check(sizeBefore == layout.targetSize(), "basic targetSize mismatch: " + sizeBefore + " vs " + layout.targetSize());
        clearExtSlot(layout, basic);
        check(swap.swap(basic, info.shadowClass), "basic swap failed for " + info.shape.name);
        check(basic.getClass() == info.shadowClass, "basic getClass mismatch");
        long sizeAfter = inst.getObjectSize(basic);
        if (sizeAfter != sizeBefore) {
            severe(info, "getObjectSize changed after swap: " + sizeBefore + " -> " + sizeAfter);
        }
        assertFieldsEqual(info, basic, basicBefore, "basic");
        check("patched".equals(callHello(info.targetClass, basic)), "basic hello not patched");
        check(basic instanceof Extra && "extra".equals(((Extra) basic).extra()), "basic Extra failed");
        check(System.identityHashCode(basic) == basicHash, "basic identityHashCode changed");
        ext.set(basic, "stage2", "value", "v1");
        check("v1".equals(ext.get(basic, "stage2", "value")), "ext basic read/write failed");
        final class Payload {
            final int tag;
            Payload(int tag) { this.tag = tag; }
        }
        Payload payload = new Payload(7);
        ext.set(basic, "stage2", "youngRef", payload);
        Object bucket = U.getReference(basic, layout.extOffset());
        check(bucket != null, "ext $ext field is null after set");
        WeakReference<Object> weakBucket = new WeakReference<>(bucket);
        WeakReference<Object> weakPayload = new WeakReference<>(payload);
        bucket = null;
        payload = null;
        forceGcCycles(2);
        waitForGcAbove(0, 100);
        check(weakBucket.get() != null, "$ext bucket was collected");
        check(weakPayload.get() != null, "$ext payload was collected");
        Object got = ext.get(basic, "stage2", "youngRef");
        check(got == weakPayload.get(), "$ext payload identity changed");
        check(((Payload) got).tag == 7, "$ext payload content wrong");
        ext.set(basic, "stage2", "youngRef", "rewritten");
        check("rewritten".equals(ext.get(basic, "stage2", "youngRef")), "$ext rewrite after GC failed");
        System.out.println("SAFETY_BASIC shape=" + info.shape.name + " targetSize=" + layout.targetSize()
                + " extOffset=" + layout.extOffset() + " tailSlack=" + layout.tailSlack()
                + " getObjectSizeBefore=" + sizeBefore + " getObjectSizeAfter=" + sizeAfter);

        // Stress rounds: young and old/pre-promoted, with $ext pointing to young objects in old round.
        runStressRound(info, layout, ext, swap, inst, objectCount, false);
        runStressRound(info, layout, ext, swap, inst, objectCount, true);
    }

    private static void runStressRound(Info info, FieldLayoutProbe.LayoutInfo layout, ExtMode ext,
                                       KlassSwap swap, Instrumentation inst, int count, boolean oldRound)
            throws Exception {
        Object[] objects = new Object[count];
        List<List<FieldSnap>> snapshots = new ArrayList<>(count);
        int[] hashes = new int[count];
        for (int i = 0; i < count; i++) {
            Object obj = info.targetClass.getConstructor().newInstance();
            snapshots.add(setAndSnapshot(obj, 1000 + i));
            objects[i] = obj;
            hashes[i] = System.identityHashCode(obj);
        }
        long gc0 = gcCount();
        long minor0 = minorGcCount();
        long promoteGc = gc0;
        long promoteMinor = minor0;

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
                    if ((iter & 255) == 0) {
                        Thread.yield();
                    }
                } catch (OutOfMemoryError e) {
                    Thread.yield();
                }
            }
        }, "stage2-alloc");
        allocator.setDaemon(true);
        allocator.start();

        Method hello = info.targetClass.getMethod("hello");
        List<FieldAccess> accesses = collectFieldAccesses(info.targetClass);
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
                            throw new AssertionError("unexpected hello: " + h);
                        }
                        for (FieldAccess fa : accesses) {
                            fa.read(obj);
                        }
                        if ((iter & 7) == 0) {
                            synchronized (obj) {
                                // exercise monitor while swapping
                            }
                        }
                    } catch (Throwable t) {
                        workerError.compareAndSet(null, t);
                    }
                }
            }, "stage2-worker-" + wid);
            workers[w].setDaemon(true);
            workers[w].start();
        }

        int swapFail = 0;
        int immediateClassFail = 0;
        WeakReference<Object>[] weakPayloads = newWeakRefArray(count);
        WeakReference<Object>[] weakBuckets = newWeakRefArray(count);
        int[] expectedTags = new int[count];
        // Swap while the objects are still young. Under generational ZGC, swapping
        // an already-tenured object to a shadow class with a new reference field
        // was observed to crash the GC (documented in RESULTS.md); swapping before
        // promotion keeps the object in the old generation before $ext is published.
        for (int i = 0; i < count; i++) {
            Object ref = objects[i];
            // The slack slot is only a declared reference field once the klass pointer
            // points at Shadow. Clear the padding slot while it is still Target padding
            // so a GC between the swap and the first ExtMode.set never treats stale
            // padding bytes as an oop.
            clearExtSlot(layout, ref);
            if (!swap.swap(ref, info.shadowClass)) {
                swapFail++;
                continue;
            }
            if (ref.getClass() != info.shadowClass) {
                immediateClassFail++;
            }
            if (!oldRound) {
                initExtPayload(ext, layout, ref, i, weakPayloads, weakBuckets, expectedTags);
            }
        }
        if (oldRound) {
            // Promote the already-swapped shadow instances to the old generation,
            // then publish young $ext payloads (old -> young store barrier test).
            forceGcCycles(4);
            waitForGcAbove(gc0, 3000);
            promoteGc = gcCount();
            promoteMinor = minorGcCount();
            for (int i = 0; i < count; i++) {
                initExtPayload(ext, layout, objects[i], i, weakPayloads, weakBuckets, expectedTags);
            }
        }
        WeakReference<Object>[] finalWeakPayloads = weakPayloads;
        WeakReference<Object>[] finalWeakBuckets = weakBuckets;

        long minorBefore = minorGcCount();
        long totalBefore = gcCount();
        // Let background allocation trigger young collections while old objects reference young payloads.
        long minorDeadline = System.currentTimeMillis() + 3000;
        while (minorGcCount() <= minorBefore && System.currentTimeMillis() < minorDeadline) {
            Thread.sleep(20);
        }
        long minorAfter = minorGcCount();
        // Also force full/major GC cycles.
        for (int k = 0; k < 3; k++) {
            System.gc();
            Thread.sleep(30);
        }
        long totalAfter = waitForGcAbove(totalBefore, 3000);

        int reverted = 0;
        int notShadow = 0;
        int swapBad = swapFail;
        int immediateBad = immediateClassFail;
        int sizeBad = 0;
        int fieldBad = 0;
        int helloBad = 0;
        int hashBad = 0;
        int weakBad = 0;
        int extBad = 0;
        int workerBad = workerError.get() == null ? 0 : 1;
        for (int i = 0; i < count; i++) {
            Object ref = objects[i];
            if (ref.getClass() == info.targetClass) reverted++;
            if (ref.getClass() != info.shadowClass) notShadow++;
            if (inst.getObjectSize(ref) != layout.targetSize()) sizeBad++;
            try {
                assertFieldsEqual(info, ref, snapshots.get(i), "stress-" + info.shape.name + "-" + i);
            } catch (AssertionError e) {
                fieldBad++;
            }
            if (!"patched".equals(callHello(info.targetClass, ref))) helloBad++;
            if (System.identityHashCode(ref) != hashes[i]) hashBad++;
            Object wp = weakPayloadGet(finalWeakPayloads, i);
            Object wb = weakBucketGet(finalWeakBuckets, i);
            Object got = ext.get(ref, "stage2", "value");
            if (wp == null || wb == null || got != wp) {
                weakBad++;
            } else if (!(got instanceof YoungPayload) || ((YoungPayload) got).tag != expectedTags[i]) {
                extBad++;
            }
            if (got == null) {
                extBad++;
            } else {
                ext.set(ref, "stage2", "value", "rw-" + i);
                if (!("rw-" + i).equals(ext.get(ref, "stage2", "value"))) extBad++;
            }
        }
        stop.set(true);
        allocator.join(3000);
        for (Thread worker : workers) worker.join(3000);
        if (workerError.get() != null) workerError.get().printStackTrace(System.out);
        StringBuilder sb = new StringBuilder();
        sb.append("SAFETY_STRESS shape=").append(info.shape.name)
                .append(" round=").append(oldRound ? "old" : "young")
                .append(" objects=").append(count)
                .append(" swapFail=").append(swapBad)
                .append(" immediateClassFail=").append(immediateBad)
                .append(" revertedToTarget=").append(reverted)
                .append(" notShadow=").append(notShadow)
                .append(" sizeBad=").append(sizeBad)
                .append(" fieldBad=").append(fieldBad)
                .append(" helloBad=").append(helloBad)
                .append(" hashBad=").append(hashBad)
                .append(" weakBad=").append(weakBad)
                .append(" extBad=").append(extBad)
                .append(" workerBad=").append(workerBad)
                .append(" gc=").append(gc0).append("->").append(totalAfter)
                .append(" minorGc=").append(promoteMinor).append("->").append(minorAfter)
                .append(" promoteGc=").append(gc0).append("->").append(promoteGc)
                .append(" allocatedMb=").append(allocated.get() / (1024 * 1024));
        System.out.println(sb);
        if (swapBad > 0 || immediateBad > 0) severe(info, "swap failure in stress: " + sb);
        if (reverted > 0 || notShadow > 0) severe(info, "silent loss in stress: " + sb);
        if (sizeBad > 0) severe(info, "getObjectSize changed in stress: " + sb);
        if (fieldBad > 0) severe(info, "old field values changed in stress: " + sb);
        if (helloBad > 0 || hashBad > 0 || weakBad > 0 || extBad > 0 || workerBad > 0) {
            severe(info, "stress verification failed: " + sb);
        }
    }

    private static final class YoungPayload {
        final int tag;
        YoungPayload(int tag) {
            this.tag = tag;
        }
    }

    private static void clearExtSlot(FieldLayoutProbe.LayoutInfo layout, Object target) {
        U.putReference(target, layout.extOffset(), null);
    }

    private static void initExtPayload(ExtMode ext, FieldLayoutProbe.LayoutInfo layout, Object ref, int index,
                                       WeakReference<Object>[] weakPayloads,
                                       WeakReference<Object>[] weakBuckets, int[] expectedTags) {
        YoungPayload payload = new YoungPayload(index + 1);
        expectedTags[index] = payload.tag;
        ext.set(ref, "stage2", "value", payload);
        Object bucket = U.getReference(ref, layout.extOffset());
        weakBucketStore(weakBuckets, index, bucket);
        weakPayloadStore(weakPayloads, index, payload);
    }

    @SuppressWarnings("unchecked")
    private static WeakReference<Object>[] newWeakRefArray(int n) {
        return new WeakReference[n];
    }

    private static void weakBucketStore(WeakReference<Object>[] arr, int i, Object o) {
        arr[i] = new WeakReference<>(o);
    }

    private static void weakPayloadStore(WeakReference<Object>[] arr, int i, Object o) {
        arr[i] = new WeakReference<>(o);
    }

    private static Object weakPayloadGet(WeakReference<Object>[] arr, int i) {
        return arr[i] == null ? null : arr[i].get();
    }

    private static Object weakBucketGet(WeakReference<Object>[] arr, int i) {
        return arr[i] == null ? null : arr[i].get();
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
            throw new IllegalStateException("unsupported type " + type);
        }
    }

    private static List<FieldAccess> collectFieldAccesses(Class<?> targetClass) {
        List<FieldAccess> result = new ArrayList<>();
        for (Class<?> c = targetClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getName().equals("$ext")) continue;
                result.add(new FieldAccess(f, U.objectFieldOffset(f), f.getType()));
            }
        }
        return result;
    }

    private static List<FieldSnap> setAndSnapshot(Object target, int seed) throws Exception {
        List<FieldSnap> snaps = new ArrayList<>();
        int i = 0;
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getName().equals("$ext")) continue;
                long off = U.objectFieldOffset(f);
                Class<?> t = f.getType();
                Object value;
                boolean ref = !t.isPrimitive();
                if (t == int.class) { value = seed * 31 + i; U.putInt(target, off, (Integer) value); }
                else if (t == long.class) { value = (long) seed * 1_000_003L + i; U.putLong(target, off, (Long) value); }
                else if (t == float.class) { value = seed + i * 0.25f; U.putFloat(target, off, (Float) value); }
                else if (t == double.class) { value = seed * 1.5 + i; U.putDouble(target, off, (Double) value); }
                else if (t == boolean.class) { value = ((seed + i) & 1) == 0; U.putBoolean(target, off, (Boolean) value); }
                else if (t == byte.class) { value = (byte) (seed + i); U.putByte(target, off, (Byte) value); }
                else if (t == short.class) { value = (short) (seed + i); U.putShort(target, off, (Short) value); }
                else if (t == char.class) { value = (char) ('A' + ((seed + i) % 26)); U.putChar(target, off, (Character) value); }
                else {
                    if (t.isArray()) {
                        Class<?> comp = t.getComponentType();
                        Object arr = Array.newInstance(comp, 2);
                        if (comp == int.class) { Array.setInt(arr, 0, seed + i); Array.setInt(arr, 1, seed - i); }
                        else if (comp == long.class) { Array.setLong(arr, 0, seed + i); Array.setLong(arr, 1, seed - i); }
                        else { Array.set(arr, 0, new Object()); Array.set(arr, 1, new Object()); }
                        value = arr;
                    } else {
                        value = new Object();
                    }
                    U.putReference(target, off, value);
                }
                snaps.add(new FieldSnap(f.getName(), ref, value));
                i++;
            }
        }
        return snaps;
    }

    private static void assertFieldsEqual(Info info, Object obj, List<FieldSnap> before, String label) {
        Map<String, FieldSnap> byName = new LinkedHashMap<>();
        for (FieldSnap s : before) {
            // Field names are unique across our shapes; include declaring class not needed here.
            byName.put(s.name, s);
        }
        int seen = 0;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getName().equals("$ext")) continue;
                FieldSnap expected = byName.get(f.getName());
                if (expected == null) continue;
                seen++;
                long off = U.objectFieldOffset(f);
                Class<?> t = f.getType();
                Object actual;
                if (t == int.class) actual = U.getInt(obj, off);
                else if (t == long.class) actual = U.getLong(obj, off);
                else if (t == float.class) actual = U.getFloat(obj, off);
                else if (t == double.class) actual = U.getDouble(obj, off);
                else if (t == boolean.class) actual = U.getBoolean(obj, off);
                else if (t == byte.class) actual = U.getByte(obj, off);
                else if (t == short.class) actual = U.getShort(obj, off);
                else if (t == char.class) actual = U.getChar(obj, off);
                else actual = U.getReference(obj, off);
                if (expected.reference) {
                    if (actual != expected.value) {
                        severe(info, label + ": reference field " + f.getName() + " changed");
                    }
                } else if (!expected.value.equals(actual)) {
                    severe(info, label + ": primitive field " + f.getName() + " changed: expected="
                            + expected.value + " actual=" + actual);
                }
            }
        }
        if (seen != byName.size()) {
            severe(info, label + ": field set changed, seen=" + seen + " expected=" + byName.size());
        }
    }

    private static Object callHello(Class<?> targetClass, Object obj) throws Exception {
        Method m = targetClass.getMethod("hello");
        return m.invoke(obj);
    }

    private static void severe(Info info, String message) {
        String text = "SEVERE_DEFECT shape=" + info.shape.name + " " + message;
        System.out.println(text);
        throw new AssertionError(text);
    }

    private static byte[] readResource(String name) throws Exception {
        try (InputStream in = Stage2Main.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("resource not found: " + name);
            return in.readAllBytes();
        }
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

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
