package poc.shapes;

import io.mikaple.mixti.internal.ShadowSupport;
import io.mikaple.mixti.shadow.FastSideTable;
import io.mikaple.mixti.shadow.IdMode;
import jdk.internal.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/** Microbenchmark: old ShadowSupport vs new striped FastSideTable vs IdMode vs direct field. */
public final class SideBenchMain {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final Object A = new Object();
    private static final Object B = new Object();
    private static final String MIXIN = "bench.side";
    private static final String FIELD = "value";
    private static final int BOXES_PER_THREAD = 64;
    private static volatile Object blackhole;

    private SideBenchMain() {
    }

    public static class BoxExt {
        public byte b0, b1, b2;
        public Object $ext;
    }

    public static class BoxIdBase {
        public byte b0, b1, b2;
    }

    public static class BoxId extends BoxIdBase {
        public int $id;
    }

    public static void main(String[] args) throws Exception {
        long idOffset = U.objectFieldOffset(BoxId.class.getDeclaredField("$id"));
        IdMode idMode = new IdMode(BoxId.class, idOffset);
        System.out.println("SIDEBENCH_START jdk=" + System.getProperty("java.version")
                + " args=" + String.join(" ", java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments())
                + " extOffset=" + U.objectFieldOffset(BoxExt.class.getDeclaredField("$ext"))
                + " idOffset=" + idOffset);
        final int warmupOps = 300_000;
        final int singleOps = 64 * 31251;
        final int threadOps = 64 * 7813;
        final int rounds = 3;

        BoxExt[][] wExt = makeExtBoxes(1);
        BoxId[][] wId = makeIdBoxes(1, idMode);
        benchShadowSupport(wExt[0], warmupOps);
        benchFastSide(wExt[0], warmupOps);
        benchDirect(wExt[0], warmupOps);
        benchId(wId[0], warmupOps, idMode);

        List<Long> sOld = new ArrayList<>();
        List<Long> sFast = new ArrayList<>();
        List<Long> sId = new ArrayList<>();
        List<Long> sDirect = new ArrayList<>();
        for (int r = 0; r < rounds; r++) {
            BoxExt[][] boxes = makeExtBoxes(1);
            long t0 = System.nanoTime();
            Object last = benchShadowSupport(boxes[0], singleOps);
            long t1 = System.nanoTime();
            blackhole = last;
            sOld.add(t1 - t0);
            checkExt(boxes[0], false);

            boxes = makeExtBoxes(1);
            t0 = System.nanoTime();
            last = benchFastSide(boxes[0], singleOps);
            t1 = System.nanoTime();
            blackhole = last;
            sFast.add(t1 - t0);
            checkExt(boxes[0], true);

            boxes = makeExtBoxes(1);
            t0 = System.nanoTime();
            last = benchDirect(boxes[0], singleOps);
            t1 = System.nanoTime();
            blackhole = last;
            sDirect.add(t1 - t0);
            checkDirect(boxes[0]);

            BoxId[][] idBoxes = makeIdBoxes(1, idMode);
            t0 = System.nanoTime();
            last = benchId(idBoxes[0], singleOps, idMode);
            t1 = System.nanoTime();
            blackhole = last;
            sId.add(t1 - t0);
            checkId(idBoxes[0], idMode);
        }

        List<Long> tOld = new ArrayList<>();
        List<Long> tFast = new ArrayList<>();
        List<Long> tId = new ArrayList<>();
        List<Long> tDirect = new ArrayList<>();
        for (int r = 0; r < rounds; r++) {
            tOld.add(runThreaded("old-shadow-support", idMode, 8, threadOps));
            tFast.add(runThreaded("fast-side-table", idMode, 8, threadOps));
            tId.add(runThreaded("id", idMode, 8, threadOps));
            tDirect.add(runThreaded("direct", idMode, 8, threadOps));
        }

        print("old-shadow-support", 1, singleOps, sOld);
        print("fast-side-table", 1, singleOps, sFast);
        print("id", 1, singleOps, sId);
        print("direct", 1, singleOps, sDirect);
        print("old-shadow-support", 8, threadOps * 8L, tOld);
        print("fast-side-table", 8, threadOps * 8L, tFast);
        print("id", 8, threadOps * 8L, tId);
        print("direct", 8, threadOps * 8L, tDirect);
        System.out.println("SIDEBENCH_DONE");
    }

    private static BoxExt[][] makeExtBoxes(int threads) {
        BoxExt[][] all = new BoxExt[threads][];
        for (int t = 0; t < threads; t++) {
            all[t] = new BoxExt[BOXES_PER_THREAD];
            for (int i = 0; i < BOXES_PER_THREAD; i++) {
                BoxExt b = new BoxExt();
                b.$ext = A;
                ShadowSupport.setSide(b, MIXIN, FIELD, A);
                FastSideTable.setSide(b, MIXIN, FIELD, A);
                all[t][i] = b;
            }
        }
        return all;
    }

    private static BoxId[][] makeIdBoxes(int threads, IdMode idMode) {
        BoxId[][] all = new BoxId[threads][];
        for (int t = 0; t < threads; t++) {
            all[t] = new BoxId[BOXES_PER_THREAD];
            for (int i = 0; i < BOXES_PER_THREAD; i++) {
                BoxId b = new BoxId();
                idMode.set(b, MIXIN, FIELD, A);
                all[t][i] = b;
            }
        }
        return all;
    }

    private static void checkExt(BoxExt[] boxes, boolean fast) {
        for (BoxExt b : boxes) {
            Object v = fast ? FastSideTable.getSide(b, MIXIN, FIELD) : ShadowSupport.getSide(b, MIXIN, FIELD);
            if (v != B) throw new AssertionError("ext bench toggle failed");
        }
    }

    private static void checkId(BoxId[] boxes, IdMode idMode) {
        for (BoxId b : boxes) {
            if (idMode.get(b, MIXIN, FIELD) != B) throw new AssertionError("id bench toggle failed");
        }
    }

    private static void checkDirect(BoxExt[] boxes) {
        for (BoxExt b : boxes) {
            if (b.$ext != B) throw new AssertionError("direct bench toggle failed");
        }
    }

    private static Object benchShadowSupport(BoxExt[] boxes, int iters) {
        int mask = boxes.length - 1;
        Object last = null;
        for (int i = 0; i < iters; i++) {
            BoxExt b = boxes[i & mask];
            Object v = ShadowSupport.getSide(b, MIXIN, FIELD);
            ShadowSupport.setSide(b, MIXIN, FIELD, v == A ? B : A);
            last = v;
        }
        return last;
    }

    private static Object benchFastSide(BoxExt[] boxes, int iters) {
        int mask = boxes.length - 1;
        Object last = null;
        for (int i = 0; i < iters; i++) {
            BoxExt b = boxes[i & mask];
            Object v = FastSideTable.getSide(b, MIXIN, FIELD);
            FastSideTable.setSide(b, MIXIN, FIELD, v == A ? B : A);
            last = v;
        }
        return last;
    }

    private static Object benchId(BoxId[] boxes, int iters, IdMode idMode) {
        int mask = boxes.length - 1;
        Object last = null;
        for (int i = 0; i < iters; i++) {
            BoxId b = boxes[i & mask];
            Object v = idMode.get(b, MIXIN, FIELD);
            idMode.set(b, MIXIN, FIELD, v == A ? B : A);
            last = v;
        }
        return last;
    }

    private static Object benchDirect(BoxExt[] boxes, int iters) {
        int mask = boxes.length - 1;
        Object last = null;
        for (int i = 0; i < iters; i++) {
            BoxExt b = boxes[i & mask];
            Object v = b.$ext;
            b.$ext = v == A ? B : A;
            last = v;
        }
        return last;
    }

    private static long runThreaded(String kind, IdMode idMode, int threads, int itersPerThread) throws Exception {
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        Object[] lasts = new Object[threads];
        Throwable[] errors = new Throwable[threads];
        BoxExt[][] extBoxes = kind.equals("id") ? null : makeExtBoxes(threads);
        BoxId[][] idBoxes = kind.equals("id") ? makeIdBoxes(threads, idMode) : null;
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int id = t;
            workers[t] = new Thread(() -> {
                ready.countDown();
                try {
                    start.await();
                    Object last;
                    if (kind.equals("old-shadow-support")) {
                        last = benchShadowSupport(extBoxes[id], itersPerThread);
                        checkExt(extBoxes[id], false);
                    } else if (kind.equals("fast-side-table")) {
                        last = benchFastSide(extBoxes[id], itersPerThread);
                        checkExt(extBoxes[id], true);
                    } else if (kind.equals("id")) {
                        last = benchId(idBoxes[id], itersPerThread, idMode);
                        checkId(idBoxes[id], idMode);
                    } else {
                        last = benchDirect(extBoxes[id], itersPerThread);
                        checkDirect(extBoxes[id]);
                    }
                    lasts[id] = last;
                } catch (Throwable e) {
                    errors[id] = e;
                } finally {
                    done.countDown();
                }
            }, "sidebench-" + kind + "-" + t);
            workers[t].start();
        }
        ready.await();
        long t0 = System.nanoTime();
        start.countDown();
        done.await();
        long t1 = System.nanoTime();
        for (int t = 0; t < threads; t++) {
            if (errors[t] != null) throw new AssertionError("side bench thread failed", errors[t]);
        }
        blackhole = lasts;
        return t1 - t0;
    }

    private static void print(String strategy, int threads, long totalOps, List<Long> nanos) {
        List<Long> sorted = new ArrayList<>(nanos);
        sorted.sort(Long::compare);
        long median = sorted.get(sorted.size() / 2);
        double nsPerOp = (double) median / (double) totalOps;
        StringBuilder raw = new StringBuilder();
        for (long n : nanos) {
            if (raw.length() > 0) raw.append(',');
            raw.append(String.format("%.2f", (double) n / (double) totalOps));
        }
        System.out.println(String.format(
                "SIDEBENCH|strategy=%s|threads=%d|ops=%d|medianNsPerOp=%.3f|roundsNsPerOp=%s",
                strategy, threads, totalOps, nsPerOp, raw));
    }
}
