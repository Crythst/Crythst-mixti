package poc.stage3;

import io.mikaple.mixti.shadow.LiveInstanceSource;
import jdk.internal.misc.Unsafe;
import poc.KlassSwap;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/** Stage 3 concurrent swap stress: workers execute methods, hold synchronized, read/write fields, wait/notify. */
public final class Stage3ConcurrencyMain {
    private static final Unsafe U = Unsafe.getUnsafe();

    private Stage3ConcurrencyMain() {
    }

    public static void main(String[] args) throws Exception {
        int durationMs = args.length > 0 ? Integer.parseInt(args[0]) : 10_000;
        int objectCount = args.length > 1 ? Integer.parseInt(args[1]) : 600;
        int workerCount = args.length > 2 ? Integer.parseInt(args[2]) : 8;
        Instrumentation inst = (Instrumentation) System.getProperties().get("poc.instrumentation");
        if (inst == null) throw new IllegalStateException("missing Instrumentation");
        System.out.println("CONCURRENCY_START jdk=" + System.getProperty("java.version")
                + " workers=" + workerCount + " objects=" + objectCount + " durationMs=" + durationMs
                + " args=" + String.join(" ", java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()));
        Class<?> target = Class.forName("poc.stage3.Stage3Target");
        byte[] bytes = readResource("/poc/stage3/Stage3TargetShadow.class");
        Class<?> shadow = MethodHandles.privateLookupIn(target, MethodHandles.lookup()).defineClass(bytes);
        check(shadow.getSuperclass() == target, "shadow superclass mismatch");
        check(shadow.getDeclaredFields().length == 0, "shadow declares fields");
        int targetSize = Stage3Util.size(inst, target.getConstructor().newInstance());
        check(targetSize == Stage3Util.size(inst, shadow.getConstructor().newInstance()), "size mismatch");

        NestedContainer levelContainer = new NestedContainer();
        ChunkedContainer entityContainer = new ChunkedContainer(16);
        WeakReferenceContainer blockContainer = new WeakReferenceContainer();
        LevelLiveInstanceSource levelSource = new LevelLiveInstanceSource(levelContainer);
        EntityLiveInstanceSource entitySource = new EntityLiveInstanceSource(entityContainer);
        BlockEntityLiveInstanceSource blockSource = new BlockEntityLiveInstanceSource(blockContainer);
        List<LiveInstanceSource> sources = List.of(levelSource, entitySource, blockSource);

        Stage3Target[] targets = new Stage3Target[objectCount];
        Stage3Util.Fields[] initial = new Stage3Util.Fields[objectCount];
        int[] hashes = new int[objectCount];
        for (int i = 0; i < objectCount; i++) {
            Stage3Target o = new Stage3Target();
            Stage3Util.setInitial(o, 1000 + i);
            targets[i] = o;
            initial[i] = Stage3Util.read(o);
            hashes[i] = System.identityHashCode(o);
            int kind = i % 3;
            if (kind == 0) levelContainer.add("chunk-" + (i / 3 % 8), o);
            else if (kind == 1) entityContainer.add(o);
            else blockContainer.add(o);
        }
        // Verify source visibility before concurrent phase.
        long sourceTotal = 0;
        for (LiveInstanceSource s : sources) {
            int c = s.snapshot(target).size();
            System.out.println("CONCURRENCY_SOURCE name=" + s.name() + " count=" + c);
            sourceTotal += c;
        }
        check(sourceTotal == objectCount, "source count mismatch " + sourceTotal);
        // Age objects a little before workers start (best-effort; not asserted).
        System.gc();
        Thread.sleep(30);
        System.gc();
        Thread.sleep(30);
        for (int i = 0; i < objectCount; i++) {
            check(Stage3Util.size(inst, targets[i]) == targetSize, "size changed before concurrency");
            check(System.identityHashCode(targets[i]) == hashes[i], "hash changed before concurrency");
        }

        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        LongAdder iterations = new LongAdder();
        LongAdder syncEntries = new LongAdder();
        LongAdder waitCalls = new LongAdder();
        LongAdder notifyCalls = new LongAdder();
        LongAdder helloOld = new LongAdder();
        LongAdder helloNew = new LongAdder();
        LongAdder helloOther = new LongAdder();
        LongAdder syncOld = new LongAdder();
        LongAdder syncNew = new LongAdder();
        LongAdder syncOther = new LongAdder();
        CountDownLatch ready = new CountDownLatch(workerCount);
        CountDownLatch start = new CountDownLatch(1);
        Thread[] workers = new Thread[workerCount];
        for (int t = 0; t < workerCount; t++) {
            final int tid = t;
            workers[t] = new Thread(() -> {
                ready.countDown();
                try {
                    start.await();
                    long iter = 0;
                    while (!stop.get() && workerError.get() == null) {
                        int idx = (int) ((iter++ * 31L + tid * 17L) % objectCount);
                        Stage3Target obj = targets[idx];
                        synchronized (obj) {
                            syncEntries.increment();
                            int nx = obj.x + 1;
                            obj.x = nx;
                            obj.y = nx;
                            obj.b = (byte) (nx & 0x7f);
                            obj.s = (short) (nx & 0x7fff);
                            obj.f = nx * 0.5f;
                            obj.d = nx * 1.5d;
                            obj.flag = (nx & 1) != 0;
                            if (obj.x != nx || obj.y != nx || obj.token == null) {
                                throw new AssertionError("field consistency failure inside synchronized");
                            }
                            String h = obj.hello();
                            if ("old".equals(h)) helloOld.increment(); else if ("new".equals(h)) helloNew.increment(); else {
                                helloOther.increment();
                                throw new AssertionError("unexpected hello result " + h);
                            }
                            String sh = obj.syncHello();
                            if ("old-sync".equals(sh)) syncOld.increment(); else if ("new-sync".equals(sh)) syncNew.increment(); else {
                                syncOther.increment();
                                throw new AssertionError("unexpected syncHello result " + sh);
                            }
                            if ((iter & 15) == 0) {
                                obj.notify();
                                notifyCalls.increment();
                            }
                            if ((iter & 63) == 0) {
                                waitCalls.increment();
                                obj.wait(1);
                                if (obj.x != obj.y) {
                                    throw new AssertionError("field consistency failure after wait");
                                }
                            }
                        }
                        iterations.increment();
                    }
                } catch (Throwable e) {
                    workerError.compareAndSet(null, e);
                } finally {
                    ready.countDown();
                }
            }, "stage3-worker-" + tid);
            workers[t].setDaemon(true);
            workers[t].start();
        }
        ready.await();
        long startNs = System.nanoTime();
        start.countDown();
        long warmDeadline = System.currentTimeMillis() + 1500;
        while (iterations.sum() < 5000 && System.currentTimeMillis() < warmDeadline) Thread.sleep(10);
        System.out.println("CONCURRENCY_BEFORE_SWAP iterations=" + iterations.sum()
                + " syncEntries=" + syncEntries.sum() + " wait=" + waitCalls.sum()
                + " notify=" + notifyCalls.sum() + " helloOld=" + helloOld.sum()
                + " helloNew=" + helloNew.sum());

        KlassSwap swap = KlassSwap.create();
        LiveInstanceSwapper swapper = new LiveInstanceSwapper(target, shadow, swap);
        for (LiveInstanceSource source : sources) {
            swapper.swapAll(source, true, 10, 1);
            if (workerError.get() != null) throw new AssertionError("worker failed during swap", workerError.get());
            long sleep = Math.max(0, 20 - (System.nanoTime() - startNs) / 1_000_000);
            if (sleep > 0) Thread.sleep(sleep);
        }
        System.out.println("CONCURRENCY_SWAP_TOTAL " + swapper.stats().summary());
        LiveInstanceSwapper.Stats stats = swapper.stats();
        check(stats.swapped == objectCount, "swapped count mismatch " + stats.swapped);
        check(stats.swapFailed == 0, "swap failed " + stats.swapFailed);
        long remaining = durationMs - (System.nanoTime() - startNs) / 1_000_000;
        if (remaining > 0) {
            // Keep workers running after all swaps, including wait/notify and method calls.
            long mid = System.currentTimeMillis() + remaining;
            while (System.currentTimeMillis() < mid && workerError.get() == null) {
                Thread.sleep(50);
            }
        }
        stop.set(true);
        for (Thread w : workers) w.join(3000);
        if (workerError.get() != null) throw new AssertionError("worker failed", workerError.get());

        System.out.println("CONCURRENCY_AFTER_STOP iterations=" + iterations.sum()
                + " syncEntries=" + syncEntries.sum() + " wait=" + waitCalls.sum()
                + " notify=" + notifyCalls.sum() + " helloOld=" + helloOld.sum()
                + " helloNew=" + helloNew.sum() + " helloOther=" + helloOther.sum()
                + " syncOld=" + syncOld.sum() + " syncNew=" + syncNew.sum()
                + " syncOther=" + syncOther.sum());

        int classBad = 0, sizeBad = 0, hashBad = 0, fieldBad = 0, methodBad = 0, syncBad = 0;
        for (int i = 0; i < objectCount; i++) {
            Stage3Target o = targets[i];
            if (o.getClass() != shadow) classBad++;
            if (Stage3Util.size(inst, o) != targetSize) sizeBad++;
            if (System.identityHashCode(o) != hashes[i]) hashBad++;
            Stage3Util.Fields f = Stage3Util.read(o);
            int x = f.x();
            boolean ok = f.y() == x
                    && f.b() == (byte) (x & 0x7f)
                    && f.s() == (short) (x & 0x7fff)
                    && Float.floatToIntBits(f.f()) == Float.floatToIntBits(x * 0.5f)
                    && Double.doubleToLongBits(f.d()) == Double.doubleToLongBits(x * 1.5d)
                    && f.flag() == ((x & 1) != 0)
                    && f.token() == initial[i].token()
                    && f.tag() == initial[i].tag()
                    && x >= initial[i].x();
            if (!ok) {
                fieldBad++;
                if (fieldBad <= 3) System.out.println("SEVERE_DEFECT concurrency fields idx=" + i + " " + f.describe()
                        + " expectedTokenSame=" + (f.token() == initial[i].token())
                        + " expectedTag=" + initial[i].tag());
            }
            try {
                if (!"new".equals(o.hello()) || !"new-sync".equals(o.syncHello()) || !(o instanceof poc.Extra)) {
                    methodBad++;
                }
            } catch (Throwable t) {
                methodBad++;
            }
            try {
                synchronized (o) {
                    if (o.x != x) syncBad++;
                }
            } catch (Throwable t) {
                syncBad++;
            }
        }
        // Idempotence check after all swaps: re-run swapper over sources while workers stopped.
        List<State> beforeIdem = new ArrayList<>();
        for (Stage3Target o : targets) {
            beforeIdem.add(new State(o.getClass(), Stage3Util.size(inst, o), System.identityHashCode(o), Stage3Util.read(o)));
        }
        for (LiveInstanceSource s : sources) swapper.swapAll(s, false);
        int idemBad = 0;
        for (int i = 0; i < objectCount; i++) {
            Object o = targets[i];
            State before = beforeIdem.get(i);
            State now = new State(o.getClass(), Stage3Util.size(inst, o), System.identityHashCode(o), Stage3Util.read(o));
            if (now.cls != before.cls || now.size != before.size || now.hash != before.hash
                    || !Stage3Util.fieldsEqual(now.fields, before.fields)) {
                idemBad++;
            }
        }
        System.out.println("CONCURRENCY_VERIFY classBad=" + classBad + " sizeBad=" + sizeBad
                + " hashBad=" + hashBad + " fieldBad=" + fieldBad + " methodBad=" + methodBad
                + " syncBad=" + syncBad + " idemBad=" + idemBad
                + " swapped=" + swapper.stats().swapped
                + " skippedAlreadyShadowSecondPass=" + swapper.stats().skippedAlreadyShadow);
        check(classBad == 0 && sizeBad == 0 && hashBad == 0 && fieldBad == 0 && methodBad == 0
                && syncBad == 0 && idemBad == 0, "concurrency verification failed");
        check(swapper.stats().swapped == objectCount, "second pass changed swapped count");
        check(swapper.stats().skippedAlreadyShadow == objectCount, "second pass skip count mismatch");
        System.out.println("CONCURRENCY_PASS");
    }

    private record State(Class<?> cls, int size, int hash, Stage3Util.Fields fields) {
    }

    private static byte[] readResource(String name) throws Exception {
        try (InputStream in = Stage3ConcurrencyMain.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("missing " + name);
            return in.readAllBytes();
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            System.out.println("SEVERE_DEFECT stage3-concurrency: " + msg);
            System.out.flush();
            throw new AssertionError(msg);
        }
    }
}
