package poc.stage3;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Deterministic gate for the in-flight method test: target method enters and waits; shadow override returns immediately. */
public final class Stage3Gate {
    private static volatile CountDownLatch entered = new CountDownLatch(1);
    private static volatile CountDownLatch release = new CountDownLatch(1);

    private Stage3Gate() {
    }

    public static void reset() {
        entered = new CountDownLatch(1);
        release = new CountDownLatch(1);
    }

    public static void awaitRelease() {
        CountDownLatch e = entered;
        CountDownLatch r = release;
        e.countDown();
        try {
            r.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(ex);
        }
    }

    public static boolean awaitEntered(long timeoutMs) throws InterruptedException {
        return entered.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    public static void release() {
        release.countDown();
    }
}
