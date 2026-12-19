package poc.shapes;

import io.mikaple.mixti.internal.ShadowSupport;
import io.mikaple.mixti.shadow.FastSideTable;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/** Functional parity test for FastSideTable vs existing ShadowSupport side-table API. */
public final class FastSideTableParityMain {
    private static final class EqualsTarget {
        final int id;
        EqualsTarget(int id) { this.id = id; }
        @Override public boolean equals(Object o) { return o instanceof EqualsTarget; }
        @Override public int hashCode() { return 1; }
    }

    private FastSideTableParityMain() {
    }

    public static void main(String[] args) throws Exception {
        Object a = new Object();
        Object b = new Object();
        check(FastSideTable.getSide(a, "m", "f") == null, "absent fast get");
        check(ShadowSupport.getSide(a, "m", "f") == null, "absent old get");
        Object v1 = new Object();
        Object v2 = new Object();
        Object v3 = new Object();
        FastSideTable.setSide(a, "m", "f", v1);
        FastSideTable.setSide(a, "m", "g", v2);
        FastSideTable.setSide(a, "n", "f", v3);
        ShadowSupport.setSide(a, "m", "f", v1);
        ShadowSupport.setSide(a, "m", "g", v2);
        ShadowSupport.setSide(a, "n", "f", v3);
        check(FastSideTable.getSide(a, "m", "f") == v1, "fast field f");
        check(FastSideTable.getSide(a, "m", "g") == v2, "fast field g");
        check(FastSideTable.getSide(a, "n", "f") == v3, "fast mixin n");
        check(ShadowSupport.getSide(a, "m", "f") == v1, "old field f");
        check(ShadowSupport.getSide(a, "n", "f") == v3, "old mixin n");
        check(FastSideTable.getSide(b, "m", "f") == null, "target isolation");
        FastSideTable.setSide(a, "m", "f", null);
        ShadowSupport.setSide(a, "m", "f", null);
        check(FastSideTable.getSide(a, "m", "f") == null, "fast null remove");
        check(ShadowSupport.getSide(a, "m", "f") == null, "old null remove");
        check(FastSideTable.getSide(a, "m", "g") == v2, "fast other field kept");
        check(FastSideTable.getSide(a, "n", "f") == v3, "fast other mixin kept");
        // Identity semantics even if target.equals() says equal.
        EqualsTarget e1 = new EqualsTarget(1);
        EqualsTarget e2 = new EqualsTarget(2);
        FastSideTable.setSide(e1, "m", "f", v1);
        ShadowSupport.setSide(e1, "m", "f", v1);
        check(FastSideTable.getSide(e1, "m", "f") == v1, "fast e1");
        check(FastSideTable.getSide(e2, "m", "f") == null, "fast identity vs equals");
        check(ShadowSupport.getSide(e2, "m", "f") == null, "old identity vs equals");
        // NPE parity on null targets.
        String oldMsg = null;
        String fastMsg = null;
        try { ShadowSupport.getSide(null, "m", "f"); } catch (NullPointerException e) { oldMsg = e.getMessage(); }
        try { FastSideTable.getSide(null, "m", "f"); } catch (NullPointerException e) { fastMsg = e.getMessage(); }
        check(oldMsg != null && oldMsg.equals(fastMsg), "NPE message mismatch: " + oldMsg + " vs " + fastMsg);
        // Concurrent distinct targets across all stripes.
        int threads = 8;
        int perThread = 200;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> err = new AtomicReference<>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            new Thread(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        Object target = new Object();
                        Object value = new Object();
                        FastSideTable.setSide(target, "p", "f", value);
                        if (FastSideTable.getSide(target, "p", "f") != value) throw new AssertionError("concurrent get");
                        Object old = ShadowSupport.getSide(target, "p", "f");
                        if (old != null) throw new AssertionError("concurrent old isolation");
                        FastSideTable.setSide(target, "p", "f", null);
                        if (FastSideTable.getSide(target, "p", "f") != null) throw new AssertionError("concurrent remove");
                    }
                } catch (Throwable e) {
                    err.compareAndSet(null, e);
                } finally {
                    done.countDown();
                }
            }, "parity-" + tid).start();
        }
        ready.await();
        start.countDown();
        done.await();
        if (err.get() != null) throw new AssertionError("concurrent parity failed", err.get());
        System.out.println("FASTSIDETABLE_PARITY_PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
