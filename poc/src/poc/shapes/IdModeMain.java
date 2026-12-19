package poc.shapes;

import io.mikaple.mixti.shadow.FieldLayoutProbe;
import io.mikaple.mixti.shadow.IdMode;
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

/** IdMode probe, hash-special, stress, VVerify driver and Cleaner test. */
public final class IdModeMain {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static volatile Object garbageSink;
    private static volatile Object keep1;
    private static volatile Object keep2;

    private record Shape(String name, String targetName, String shadowName) {
        String shadowSimple() {
            int i = shadowName.lastIndexOf('.');
            return shadowName.substring(i + 1);
        }
    }

    private record Info(Shape shape, Class<?> target, Class<?> shadow, FieldLayoutProbe.HandleLayout layout) {
    }

    private record FieldSnap(String name, boolean reference, Object value) {
    }

    private static final List<Shape> SHAPES = List.of(
            new Shape("all-int", "poc.shapes.AllIntShape", "poc.shapes.AllIntShapeIdShadow"),
            new Shape("with-long", "poc.shapes.WithLongShape", "poc.shapes.WithLongShapeIdShadow"),
            new Shape("with-byte", "poc.shapes.WithByteShape", "poc.shapes.WithByteShapeIdShadow"),
            new Shape("multi-level", "poc.shapes.MultiLevelShape", "poc.shapes.MultiLevelShapeIdShadow"),
            new Shape("mc-like-24", "poc.shapes.McLikeA2", "poc.shapes.McLikeAIdShadow"),
            new Shape("mc-like-40", "poc.shapes.McLikeB3", "poc.shapes.McLikeBIdShadow"),
            new Shape("mc-like-56", "poc.shapes.McLikeC3", "poc.shapes.McLikeCIdShadow")
    );

    private IdModeMain() {
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "probe";
        int count = args.length > 1 ? Integer.parseInt(args[1]) : 80;
        Instrumentation inst = (Instrumentation) System.getProperties().get("poc.instrumentation");
        check(inst != null, "missing -javaagent Instrumentation");
        System.out.println("IDMODE_JDK=" + System.getProperty("java.version")
                + " ARGS=" + String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
        if (mode.equals("probe")) {
            for (Info info : loadShapes(inst)) {
                FieldLayoutProbe.HandleLayout l = info.layout;
                System.out.println("IDPROBE\t" + info.shape.name + "\t" + l.targetSize() + "\t"
                        + l.shadowSize() + "\t" + l.maxFieldEnd() + "\t" + l.tailSlack() + "\t"
                        + l.handleOffset() + "\t" + l.handleSize() + "\t" + l.handleInSlack() + "\t"
                        + l.compactHeader() + "\t" + l.reason());
            }
            return;
        }
        if (mode.equals("hash")) {
            runHashSpecial(inst);
            return;
        }
        if (mode.equals("cleaner")) {
            runCleanerTest(inst);
            return;
        }
        if (!mode.equals("stress")) {
            throw new IllegalArgumentException("Unknown mode: " + mode);
        }
        KlassSwap swap = KlassSwap.create();
        System.out.println("IDMODE_SWAP " + swap);
        boolean anyExt = false;
        for (Info info : loadShapes(inst)) {
            FieldLayoutProbe.HandleLayout layout = info.layout;
            if (!layout.usable()) {
                System.out.println("ID_SELECT\t" + info.shape.name + "\tfast-side-table\tid unavailable: "
                        + layout.reason() + "\t" + layout.describe());
                System.out.println("ID_FALLBACK shape=" + info.shape.name + " expected=true reason=" + layout.reason());
                continue;
            }
            anyExt = true;
            IdMode idMode = new IdMode(info.shadow, layout.handleOffset());
            System.out.println("ID_SELECT\t" + info.shape.name + "\tid\t" + layout.reason() + "\t"
                    + layout.describe());
            runBasic(info, layout, idMode, swap, inst);
            runStressRound(info, layout, idMode, swap, inst, count, false);
            runStressRound(info, layout, idMode, swap, inst, count, true);
        }
        System.out.println("IDMODE_STRESS_PASS anyId=" + anyExt);
    }

    private static List<Info> loadShapes(Instrumentation inst) throws Exception {
        List<Info> out = new ArrayList<>();
        for (Shape shape : SHAPES) {
            Class<?> target = Class.forName(shape.targetName);
            byte[] bytes = readResource("/poc/shapes/" + shape.shadowSimple() + ".class");
            Class<?> shadow = MethodHandles.privateLookupIn(target, MethodHandles.lookup()).defineClass(bytes);
            check(shadow.getName().equals(shape.shadowName), "shadow name mismatch " + shadow.getName());
            check(shadow.getClassLoader() == target.getClassLoader(), "loader mismatch");
            check(shadow.getSuperclass() == target, "superclass mismatch");
            FieldLayoutProbe.HandleLayout layout = FieldLayoutProbe.probeIntHandle(target, shadow, inst);
            out.add(new Info(shape, target, shadow, layout));
        }
        return out;
    }

    private static void runBasic(Info info, FieldLayoutProbe.HandleLayout layout,
                                 IdMode idMode, KlassSwap swap, Instrumentation inst) throws Exception {
        Object obj = info.target.getConstructor().newInstance();
        List<FieldSnap> before = setAndSnapshot(obj, 17);
        assertIdZero(obj, layout, "basic-before-swap");
        long sizeBefore = inst.getObjectSize(obj);
        check(sizeBefore == layout.targetSize(), "target size mismatch " + sizeBefore + " vs " + layout.targetSize());
        int hash = System.identityHashCode(obj);
        check(swap.swap(obj, info.shadow), "basic swap failed");
        check(obj.getClass() == info.shadow, "basic class mismatch");
        long sizeAfter = inst.getObjectSize(obj);
        if (sizeAfter != sizeBefore) severe(info, "getObjectSize changed " + sizeBefore + " -> " + sizeAfter);
        assertIdZero(obj, layout, "basic-after-swap");
        assertFieldsEqual(info, obj, before, "basic");
        check("patched".equals(callHello(info.target, obj)), "basic hello not patched");
        check(obj instanceof Extra && "extra".equals(((Extra) obj).extra()), "basic Extra failed");
        check(System.identityHashCode(obj) == hash, "basic identityHashCode changed");
        Object payload = new Object();
        WeakReference<Object> weak = new WeakReference<>(payload);
        idMode.set(obj, "idtest", "v", payload);
        int rawId = U.getInt(obj, layout.handleOffset());
        check(rawId != 0, "IdMode did not assign nonzero $id");
        check(idMode.get(obj, "idtest", "v") == payload, "IdMode basic get mismatch");
        payload = null;
        forceGcCycles(2);
        waitForGcAbove(0, 100);
        check(weak.get() != null, "IdMode payload collected");
        check(idMode.get(obj, "idtest", "v") == weak.get(), "IdMode identity changed after GC");
        check(U.getInt(obj, layout.handleOffset()) == rawId, "$id handle overwritten");
        idMode.set(obj, "idtest", "v", "rewritten");
        check("rewritten".equals(idMode.get(obj, "idtest", "v")), "IdMode rewrite failed");
        assertFieldsEqual(info, obj, before, "basic-after-gc");
        check(System.identityHashCode(obj) == hash, "basic hash changed after GC");
        System.out.println("ID_SAFETY_BASIC shape=" + info.shape.name + " targetSize=" + sizeBefore
                + " handleOffset=" + layout.handleOffset() + " tailSlack=" + layout.tailSlack()
                + " idRaw=" + rawId + " hash=" + hash);
    }

    private static void runStressRound(Info info, FieldLayoutProbe.HandleLayout layout, IdMode idMode,
                                       KlassSwap swap, Instrumentation inst, int count, boolean oldDirect)
            throws Exception {
        Object[] objects = new Object[count];
        List<List<FieldSnap>> snapshots = new ArrayList<>(count);
        int[] hashes = new int[count];
        for (int i = 0; i < count; i++) {
            Object obj = info.target.getConstructor().newInstance();
            snapshots.add(setAndSnapshot(obj, 1000 + i));
            assertIdZero(obj, layout, "stress-" + i + "-before");
            objects[i] = obj;
            hashes[i] = System.identityHashCode(obj);
        }
        long gc0 = gcCount();
        long minor0 = minorGcCount();
        long promoteGc = gc0;
        long promoteMinor = minor0;
        if (oldDirect) {
            // Promote the objects while they are still Target, then swap the old objects.
            forceGcCycles(4);
            triggerMinorCycles(8, 3000);
            promoteGc = gcCount();
            promoteMinor = minorGcCount();
            for (Object o : objects) {
                check(o.getClass() == info.target, "forceGcCycles changed class");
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
        }, "id-alloc");
        allocator.setDaemon(true);
        allocator.start();

        java.lang.reflect.Method hello = info.target.getMethod("hello");
        List<FieldAccess> accesses = collectFieldAccesses(info.target);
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
                        for (FieldAccess fa : accesses) fa.read(obj);
                        if ((iter & 7) == 0) {
                            synchronized (obj) { }
                        }
                    } catch (Throwable t) {
                        workerError.compareAndSet(null, t);
                    }
                }
            }, "id-worker-" + wid);
            workers[w].setDaemon(true);
            workers[w].start();
        }

        int swapFail = 0;
        int immediateClassFail = 0;
        int idZeroBeforeFail = 0;
        int idZeroAfterFail = 0;
        int[] rawIds = new int[count];
        WeakReference<Object>[] weakValues = newWeakRefArray(count);
        Object[] values = new Object[count];
        for (int i = 0; i < count; i++) {
            Object ref = objects[i];
            try {
                assertIdZero(ref, layout, "stress-loop-" + i);
            } catch (AssertionError e) {
                idZeroBeforeFail++;
                severe(info, e.getMessage());
            }
            if (!swap.swap(ref, info.shadow)) {
                swapFail++;
                continue;
            }
            if (ref.getClass() != info.shadow) immediateClassFail++;
            if (U.getInt(ref, layout.handleOffset()) != 0) {
                idZeroAfterFail++;
                severe(info, "after swap $id region not zero: " + U.getInt(ref, layout.handleOffset()));
            }
            Object value = new Object();
            values[i] = value;
            weakValueStore(weakValues, i, value);
            idMode.set(ref, "idtest", "v", value);
            rawIds[i] = U.getInt(ref, layout.handleOffset());
            if (rawIds[i] == 0) severe(info, "IdMode assigned zero id");
        }
        values = null; // payloads must be kept by IdMode slots, not a local array

        // Trigger minor GC (allocation) and multiple major GC cycles while ids are live.
        long minorBefore = minorGcCount();
        long minorDeadline = System.currentTimeMillis() + 3000;
        while (minorGcCount() <= minorBefore && System.currentTimeMillis() < minorDeadline) Thread.sleep(20);
        long minorAfter = minorGcCount();
        long majorBefore = majorGcCount();
        for (int k = 0; k < 4; k++) {
            System.gc();
            Thread.sleep(30);
        }
        long majorAfter = waitForMajorAbove(majorBefore, 3000);
        long totalAfter = gcCount();

        int reverted = 0;
        int notShadow = 0;
        int sizeBad = 0;
        int fieldBad = 0;
        int helloBad = 0;
        int hashBad = 0;
        int idRawBad = 0;
        int idValueBad = 0;
        int weakBad = 0;
        int workerBad = workerError.get() == null ? 0 : 1;
        for (int i = 0; i < count; i++) {
            Object ref = objects[i];
            if (ref.getClass() == info.target) reverted++;
            if (ref.getClass() != info.shadow) notShadow++;
            if (inst.getObjectSize(ref) != layout.targetSize()) sizeBad++;
            try {
                assertFieldsEqual(info, ref, snapshots.get(i), "stress-" + info.shape.name + "-" + i);
            } catch (AssertionError e) {
                fieldBad++;
            }
            if (!"patched".equals(callHello(info.target, ref))) helloBad++;
            if (System.identityHashCode(ref) != hashes[i]) hashBad++;
            int rawId = U.getInt(ref, layout.handleOffset());
            if (rawId == 0 || rawId != rawIds[i]) idRawBad++;
            Object weak = weakValueGet(weakValues, i);
            Object got = idMode.get(ref, "idtest", "v");
            if (weak == null || got != weak) weakBad++;
            if (got != weak || got == null) {
                idValueBad++;
            } else {
                idMode.set(ref, "idtest", "v", "rw-" + i);
                if (!("rw-" + i).equals(idMode.get(ref, "idtest", "v"))) idValueBad++;
                if (U.getInt(ref, layout.handleOffset()) != rawId) idRawBad++;
            }
        }
        stop.set(true);
        allocator.join(3000);
        for (Thread worker : workers) worker.join(3000);
        if (workerError.get() != null) workerError.get().printStackTrace(System.out);
        StringBuilder sb = new StringBuilder();
        sb.append("ID_STRESS shape=").append(info.shape.name)
                .append(" round=").append(oldDirect ? "old-direct" : "young")
                .append(" objects=").append(count)
                .append(" swapFail=").append(swapFail)
                .append(" immediateClassFail=").append(immediateClassFail)
                .append(" idZeroBeforeFail=").append(idZeroBeforeFail)
                .append(" idZeroAfterFail=").append(idZeroAfterFail)
                .append(" revertedToTarget=").append(reverted)
                .append(" notShadow=").append(notShadow)
                .append(" sizeBad=").append(sizeBad)
                .append(" fieldBad=").append(fieldBad)
                .append(" helloBad=").append(helloBad)
                .append(" hashBad=").append(hashBad)
                .append(" idRawBad=").append(idRawBad)
                .append(" idValueBad=").append(idValueBad)
                .append(" weakBad=").append(weakBad)
                .append(" workerBad=").append(workerBad)
                .append(" gc=").append(gc0).append("->").append(totalAfter)
                .append(" promoteGc=").append(gc0).append("->").append(promoteGc)
                .append(" promoteMinor=").append(minor0).append("->").append(promoteMinor)
                .append(" minorGc=").append(promoteMinor).append("->").append(minorAfter)
                .append(" major=").append(majorBefore).append("->").append(majorAfter)
                .append(" allocatedMb=").append(allocated.get() / (1024 * 1024));
        System.out.println(sb);
        if (swapFail > 0 || immediateClassFail > 0 || idZeroBeforeFail > 0 || idZeroAfterFail > 0) {
            severe(info, "swap/id zero failure: " + sb);
        }
        if (reverted > 0 || notShadow > 0) severe(info, "silent loss: " + sb);
        if (sizeBad > 0) severe(info, "getObjectSize changed: " + sb);
        if (fieldBad > 0) severe(info, "old fields changed: " + sb);
        if (helloBad > 0 || hashBad > 0 || idRawBad > 0 || idValueBad > 0 || weakBad > 0 || workerBad > 0) {
            severe(info, "verification failure: " + sb);
        }
    }

    private static void runHashSpecial(Instrumentation inst) throws Exception {
        Class<?> target = Class.forName("poc.shapes.WithByteShape");
        byte[] bytes = readResource("/poc/shapes/WithByteShapeIdShadow.class");
        Class<?> shadow = MethodHandles.privateLookupIn(target, MethodHandles.lookup()).defineClass(bytes);
        FieldLayoutProbe.HandleLayout layout = FieldLayoutProbe.probeIntHandle(target, shadow, inst);
        System.out.println("ID_HASH_LAYOUT " + layout.describe());
        if (!layout.usable()) {
            System.out.println("ID_HASH_UNAVAILABLE reason=" + layout.reason());
            return;
        }
        IdMode idMode = new IdMode(shadow, layout.handleOffset());
        KlassSwap swap = KlassSwap.create();
        // Scenario A: hash -> GC move -> swap -> assign id -> GC move.
        Object a = target.getConstructor().newInstance();
        List<FieldSnap> snapA = setAndSnapshot(a, 71);
        int hashA = System.identityHashCode(a);
        assertIdZero(a, layout, "hash-A-before-swap");
        keep1 = a;
        long g0 = gcCount();
        churnGc();
        long g1 = gcCount();
        check(g1 > g0, "hash A: GC count did not advance");
        check(System.identityHashCode(a) == hashA, "hash A changed after pre-swap GC");
        assertFieldsEqualForClass(a, snapA, "hash-A-pre-swap-gc");
        check(swap.swap(a, shadow), "hash A swap failed");
        check(a.getClass() == shadow, "hash A class mismatch");
        assertIdZero(a, layout, "hash-A-after-swap");
        check(System.identityHashCode(a) == hashA, "hash A overwritten by swap");
        Object payloadA = new Object();
        WeakReference<Object> weakA = new WeakReference<>(payloadA);
        idMode.set(a, "hash", "v", payloadA);
        int idA = U.getInt(a, layout.handleOffset());
        check(idA != 0, "hash A id not assigned");
        check(System.identityHashCode(a) == hashA, "hash A overwritten by IdMode.set");
        payloadA = null;
        keep1 = a;
        churnGc();
        check(System.identityHashCode(a) == hashA, "hash A changed after post-swap GC");
        check(U.getInt(a, layout.handleOffset()) == idA, "$id A overwritten after GC");
        check(weakA.get() != null, "payload A collected");
        check(idMode.get(a, "hash", "v") == weakA.get(), "IdMode value A broken after GC");
        assertFieldsEqualForClass(a, snapA, "hash-A-post-swap-gc");
        System.out.println("ID_HASH_A hash=" + hashA + " id=" + idA + " gc=" + g0 + "->" + g1);

        // Scenario B: swap -> take hash after swap -> assign id -> GC move.
        Object b = target.getConstructor().newInstance();
        List<FieldSnap> snapB = setAndSnapshot(b, 72);
        assertIdZero(b, layout, "hash-B-before-swap");
        check(swap.swap(b, shadow), "hash B swap failed");
        assertIdZero(b, layout, "hash-B-after-swap");
        int hashB = System.identityHashCode(b);
        Object payloadB = new Object();
        WeakReference<Object> weakB = new WeakReference<>(payloadB);
        idMode.set(b, "hash", "v", payloadB);
        int idB = U.getInt(b, layout.handleOffset());
        check(idB != 0, "hash B id not assigned");
        check(U.getInt(b, layout.handleOffset()) != 0, "hash B id zero");
        payloadB = null;
        keep2 = b;
        long g2 = gcCount();
        churnGc();
        long g3 = gcCount();
        check(g3 > g2, "hash B: GC count did not advance");
        check(System.identityHashCode(b) == hashB, "hash B changed after GC");
        check(U.getInt(b, layout.handleOffset()) == idB, "$id B overwritten after GC");
        check(weakB.get() != null, "payload B collected");
        check(idMode.get(b, "hash", "v") == weakB.get(), "IdMode value B broken after GC");
        assertFieldsEqualForClass(b, snapB, "hash-B-post-gc");
        System.out.println("ID_HASH_B hash=" + hashB + " id=" + idB + " gc=" + g2 + "->" + g3);
        System.out.println("ID_HASH_PASS");
    }

    private static void runCleanerTest(Instrumentation inst) throws Exception {
        Class<?> target = Class.forName("poc.shapes.WithByteShape");
        byte[] bytes = readResource("/poc/shapes/WithByteShapeIdShadow.class");
        Class<?> shadow = MethodHandles.privateLookupIn(target, MethodHandles.lookup()).defineClass(bytes);
        FieldLayoutProbe.HandleLayout layout = FieldLayoutProbe.probeIntHandle(target, shadow, inst);
        if (!layout.usable()) {
            System.out.println("ID_CLEANER_UNAVAILABLE reason=" + layout.reason());
            return;
        }
        IdMode idMode = new IdMode(shadow, layout.handleOffset());
        KlassSwap swap = KlassSwap.create();
        for (Object o : new Object[]{keep1, keep2}) {
            // Drop any previous test references before measuring.
        }
        keep1 = null;
        keep2 = null;
        forceGcCycles(3);
        int before = IdMode.liveSlotCount();
        // Construct the Id shadow directly: KlassSwap keeps the last swapped target in a
        // static barrier reference, so using it here would intentionally keep obj alive.
        Object obj = shadow.getConstructor().newInstance();
        assertIdZero(obj, layout, "cleaner-before-swap");
        idMode.set(obj, "cleaner", "v", new Object());
        int during = IdMode.liveSlotCount();
        check(during >= before + 1, "slot was not allocated: before=" + before + " during=" + during);
        obj = null;
        long deadline = System.currentTimeMillis() + 5000;
        int after = during;
        while (System.currentTimeMillis() < deadline) {
            forceGcCycles(1);
            Thread.sleep(50);
            after = IdMode.liveSlotCount();
            if (after < during) break;
        }
        System.out.println("ID_CLEANER before=" + before + " during=" + during + " after=" + after);
        if (!(after < during)) {
            severeRaw("Cleaner did not reclaim slot: before=" + before + " during=" + during + " after=" + after);
        }
    }

    private static void assertIdZero(Object obj, FieldLayoutProbe.HandleLayout layout, String label) {
        int raw = U.getInt(obj, layout.handleOffset());
        if (raw != 0) {
            severeRaw("$id region not zero at " + label + ": " + raw + " shape=" + layout.shadow().getName());
        }
    }

    private static void severe(Info info, String message) {
        severeRaw("shape=" + info.shape.name + " " + message);
    }

    private static void severeRaw(String message) {
        String text = "SEVERE_DEFECT " + message;
        System.out.println(text);
        System.out.flush();
        throw new AssertionError(text);
    }

    private static void churnGc() throws Exception {
        long end = System.currentTimeMillis() + 150;
        long i = 0;
        while (System.currentTimeMillis() < end) {
            byte[] b = new byte[32 * 1024];
            b[(int) (i++ & (b.length - 1))] = (byte) i;
            garbageSink = b;
            if ((i & 255) == 0) Thread.yield();
        }
        System.gc();
        Thread.sleep(30);
        for (int k = 0; k < 8; k++) {
            byte[] b = new byte[32 * 1024];
            garbageSink = b;
        }
    }

    private static void triggerMinorCycles(int targetDelta, long timeoutMs) throws Exception {
        long startMinor = minorGcCount();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong allocated = new AtomicLong();
        Thread t = new Thread(() -> {
            long i = 0;
            while (!stop.get()) {
                try {
                    byte[] b = new byte[32 * 1024];
                    b[(int) (i++ & (b.length - 1))] = (byte) i;
                    garbageSink = b;
                    allocated.addAndGet(b.length);
                    if ((i & 255) == 0) Thread.yield();
                } catch (OutOfMemoryError e) {
                    Thread.yield();
                }
            }
        }, "id-promote-alloc");
        t.setDaemon(true);
        t.start();
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (minorGcCount() < startMinor + targetDelta && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        stop.set(true);
        t.join(3000);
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
                if (Modifier.isStatic(f.getModifiers()) || f.getName().equals("$id")) continue;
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
                if (Modifier.isStatic(f.getModifiers()) || f.getName().equals("$id")) continue;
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
                    value = new Object();
                    U.putReference(target, off, value);
                }
                snaps.add(new FieldSnap(f.getName(), ref, value));
                i++;
            }
        }
        return snaps;
    }

    private static void assertFieldsEqualForClass(Object obj, List<FieldSnap> before, String label) {
        Map<String, FieldSnap> byName = new LinkedHashMap<>();
        for (FieldSnap s : before) byName.put(s.name, s);
        int seen = 0;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getName().equals("$id")) continue;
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
                    if (actual != expected.value) severeRaw(label + ": reference field " + f.getName() + " changed");
                } else if (!expected.value.equals(actual)) {
                    severeRaw(label + ": primitive field " + f.getName() + " changed expected="
                            + expected.value + " actual=" + actual);
                }
            }
        }
        if (seen != byName.size()) severeRaw(label + ": field count changed seen=" + seen + " expected=" + byName.size());
    }

    private static void assertFieldsEqual(Info info, Object obj, List<FieldSnap> before, String label) {
        assertFieldsEqualForClass(obj, before, "shape=" + info.shape.name + " " + label);
    }

    private static Object callHello(Class<?> targetClass, Object obj) throws Exception {
        return targetClass.getMethod("hello").invoke(obj);
    }

    private static byte[] readResource(String name) throws Exception {
        try (InputStream in = IdModeMain.class.getResourceAsStream(name)) {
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

    private static void weakValueStore(WeakReference<Object>[] arr, int i, Object o) {
        arr[i] = new WeakReference<>(o);
    }

    private static Object weakValueGet(WeakReference<Object>[] arr, int i) {
        return arr[i] == null ? null : arr[i].get();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
