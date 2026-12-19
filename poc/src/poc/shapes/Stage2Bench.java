package poc.shapes;

import io.mikaple.mixti.shadow.SideTableMode;
import io.mikaple.mixti.shadow.StorageMode;
import jdk.internal.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/** Hand-written warmup + multi-round microbenchmark for side-table vs $ext direct vs $ext Unsafe. */
public final class Stage2Bench {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final Object A = new Object();
    private static final Object B = new Object();
    private static final String MIXIN = "poc.bench";
    private static final String FIELD = "value";
    private static final int BOXES_PER_THREAD = 64;
    private static volatile Object blackhole;

    private Stage2Bench() {
    }

    public static class BenchBox {
        public byte b0, b1, b2;
        public Object $ext;
    }

    public static void main(String[] args) throws Exception {
        boolean zgc = java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()
                .stream().anyMatch(a -> a.contains("UseZGC"));
        boolean compact = U.objectFieldOffset(BenchBox.class.getDeclaredField("b0")) == 8;
        long extOffset = U.objectFieldOffset(BenchBox.class.getDeclaredField("$ext"));
        System.out.println("BENCH_START jdk=" + System.getProperty("java.version")
                + " compact=" + compact + " extOffset=" + extOffset
                + " refSize=" + U.arrayIndexScale(Object[].class)
                + " args=" + String.join(" ", java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()));
        StorageMode side = SideTableMode.INSTANCE;

        final int warmupOps = 400_000;
        final int singleOps = 64 * 31251;
        final int threadOps = 64 * 7813;
        final int timedRounds = 3;

        BenchBox[][] warmBoxes = makeBoxes(1);
        benchDirect(warmBoxes[0], warmupOps);
        benchUnsafe(warmBoxes[0], extOffset, warmupOps);
        benchSide(warmBoxes[0], warmupOps, side);

        List<Long> directSingle = new ArrayList<>();
        List<Long> unsafeSingle = new ArrayList<>();
        List<Long> sideSingle = new ArrayList<>();
        for (int r = 0; r < timedRounds; r++) {
            BenchBox[][] boxes = makeBoxes(1);
            long t0 = System.nanoTime();
            Object last = benchDirect(boxes[0], singleOps);
            long t1 = System.nanoTime();
            blackhole = last;
            directSingle.add(t1 - t0);
            checkToggled(boxes[0], null);

            boxes = makeBoxes(1);
            t0 = System.nanoTime();
            last = benchUnsafe(boxes[0], extOffset, singleOps);
            t1 = System.nanoTime();
            blackhole = last;
            unsafeSingle.add(t1 - t0);
            checkToggled(boxes[0], null);

            boxes = makeBoxes(1);
            t0 = System.nanoTime();
            last = benchSide(boxes[0], singleOps, side);
            t1 = System.nanoTime();
            blackhole = last;
            sideSingle.add(t1 - t0);
            checkToggled(boxes[0], side);
        }

        List<Long> direct8 = new ArrayList<>();
        List<Long> unsafe8 = new ArrayList<>();
        List<Long> side8 = new ArrayList<>();
        for (int r = 0; r < timedRounds; r++) {
            long[] times = runThreaded("direct", extOffset, 8, threadOps, side);
            direct8.add(times[0]);
            times = runThreaded("unsafe", extOffset, 8, threadOps, side);
            unsafe8.add(times[0]);
            times = runThreaded("side", extOffset, 8, threadOps, side);
            side8.add(times[0]);
        }

        printResult("direct", 1, singleOps, directSingle);
        printResult("unsafe", 1, singleOps, unsafeSingle);
        printResult("side", 1, singleOps, sideSingle);
        printResult("direct", 8, threadOps * 8L, direct8);
        printResult("unsafe", 8, threadOps * 8L, unsafe8);
        printResult("side", 8, threadOps * 8L, side8);
        System.out.println("BENCH_DONE");
    }

    private static BenchBox[][] makeBoxes(int threads) {
        BenchBox[][] all = new BenchBox[threads][];
        for (int t = 0; t < threads; t++) {
            all[t] = new BenchBox[BOXES_PER_THREAD];
            for (int i = 0; i < BOXES_PER_THREAD; i++) {
                BenchBox b = new BenchBox();
                b.$ext = A;
                SideTableMode.INSTANCE.set(b, MIXIN, FIELD, A);
                all[t][i] = b;
            }
        }
        return all;
    }

    private static void checkToggled(BenchBox[] boxes, StorageMode side) {
        Object expected = B; // odd operation count toggles A -> B
        for (BenchBox b : boxes) {
            Object value = side == null ? b.$ext : side.get(b, MIXIN, FIELD);
            if (value != expected) {
                throw new AssertionError("benchmark loop did not execute/toggle: " + value);
            }
        }
    }

    private static Object benchDirect(BenchBox[] boxes, int iters) {
        int mask = boxes.length - 1;
        Object last = null;
        for (int i = 0; i < iters; i++) {
            BenchBox box = boxes[i & mask];
            Object v = box.$ext;
            box.$ext = (v == A) ? B : A;
            last = v;
        }
        return last;
    }

    private static Object benchUnsafe(BenchBox[] boxes, long extOffset, int iters) {
        int mask = boxes.length - 1;
        Object last = null;
        for (int i = 0; i < iters; i++) {
            BenchBox box = boxes[i & mask];
            Object v = U.getReference(box, extOffset);
            U.putReference(box, extOffset, (v == A) ? B : A);
            last = v;
        }
        return last;
    }

    private static Object benchSide(BenchBox[] boxes, int iters, StorageMode side) {
        int mask = boxes.length - 1;
        Object last = null;
        for (int i = 0; i < iters; i++) {
            BenchBox box = boxes[i & mask];
            Object v = side.get(box, MIXIN, FIELD);
            side.set(box, MIXIN, FIELD, (v == A) ? B : A);
            last = v;
        }
        return last;
    }

    private static long[] runThreaded(String kind, long extOffset, int threads, int itersPerThread,
                                      StorageMode side) throws Exception {
        BenchBox[][] boxes = makeBoxes(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        Object[] lasts = new Object[threads];
        Throwable[] errors = new Throwable[threads];
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int id = t;
            workers[t] = new Thread(() -> {
                ready.countDown();
                try {
                    start.await();
                    Object last;
                    if (kind.equals("direct")) {
                        last = benchDirect(boxes[id], itersPerThread);
                    } else if (kind.equals("unsafe")) {
                        last = benchUnsafe(boxes[id], extOffset, itersPerThread);
                    } else {
                        last = benchSide(boxes[id], itersPerThread, side);
                    }
                    lasts[id] = last;
                    checkToggled(boxes[id], kind.equals("side") ? side : null);
                } catch (Throwable e) {
                    errors[id] = e;
                } finally {
                    done.countDown();
                }
            }, "bench-" + kind + "-" + t);
            workers[t].start();
        }
        ready.await();
        long t0 = System.nanoTime();
        start.countDown();
        done.await();
        long t1 = System.nanoTime();
        for (int t = 0; t < threads; t++) {
            if (errors[t] != null) {
                throw new AssertionError("benchmark thread failed", errors[t]);
            }
        }
        blackhole = lasts;
        return new long[]{t1 - t0};
    }

    private static void printResult(String kind, int threads, long totalOps, List<Long> nanos) {
        List<Long> sorted = new ArrayList<>(nanos);
        sorted.sort(Long::compare);
        long median = sorted.get(sorted.size() / 2);
        double nsPerOp = (double) median / (double) totalOps;
        StringBuilder raw = new StringBuilder();
        for (long n : nanos) {
            if (raw.length() > 0) raw.append(',');
            raw.append(String.format("%.2f", (double) n / (double) totalOps));
        }
        System.out.println(String.format("BENCH|kind=%s|threads=%d|ops=%d|medianNsPerOp=%.3f|roundsNsPerOp=%s",
                kind, threads, totalOps, nsPerOp, raw));
    }
}
