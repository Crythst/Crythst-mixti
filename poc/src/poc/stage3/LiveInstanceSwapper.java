package poc.stage3;

import io.mikaple.mixti.shadow.LiveInstanceSource;
import poc.KlassSwap;

import java.lang.reflect.Modifier;
import java.util.IdentityHashMap;
import java.util.List;

/** Swaps live instances using only ordinary Java references obtained from LiveInstanceSource. */
public final class LiveInstanceSwapper {
    public enum Outcome {
        SWAPPED, SKIP_FINAL, SKIP_ALREADY_SHADOW, SKIP_CLASS_MISMATCH, SWAP_FAILED
    }

    public static final class Stats {
        public long observed;
        public long swapped;
        public long skippedFinal;
        public long skippedAlreadyShadow;
        public long skippedClassMismatch;
        public long swapFailed;

        public String summary() {
            return "observed=" + observed + " swapped=" + swapped
                    + " skippedFinal=" + skippedFinal
                    + " skippedAlreadyShadow=" + skippedAlreadyShadow
                    + " skippedClassMismatch=" + skippedClassMismatch
                    + " swapFailed=" + swapFailed;
        }
    }

    private final Class<?> targetClass;
    private final Class<?> shadowClass;
    private final KlassSwap swap;
    private final Stats stats = new Stats();

    public LiveInstanceSwapper(Class<?> targetClass, Class<?> shadowClass, KlassSwap swap) {
        this.targetClass = targetClass;
        this.shadowClass = shadowClass;
        this.swap = swap;
    }

    public Stats stats() {
        return stats;
    }

    public Outcome process(Object obj, String sourceName, boolean logSkip) {
        stats.observed++;
        if (obj == null) {
            stats.skippedClassMismatch++;
            return Outcome.SKIP_CLASS_MISMATCH;
        }
        Class<?> cls = obj.getClass();
        if (cls == shadowClass) {
            stats.skippedAlreadyShadow++;
            if (logSkip) {
                System.out.println("SWAP_SKIP source=" + sourceName + " reason=already_shadow class=" + cls.getName());
            }
            return Outcome.SKIP_ALREADY_SHADOW;
        }
        if (Modifier.isFinal(cls.getModifiers()) || Modifier.isFinal(targetClass.getModifiers())) {
            stats.skippedFinal++;
            if (logSkip) {
                System.out.println("SWAP_SKIP source=" + sourceName + " reason=final class=" + cls.getName());
            }
            return Outcome.SKIP_FINAL;
        }
        if (cls != targetClass) {
            stats.skippedClassMismatch++;
            if (logSkip) {
                System.out.println("SWAP_SKIP source=" + sourceName + " reason=class_mismatch class=" + cls.getName());
            }
            return Outcome.SKIP_CLASS_MISMATCH;
        }
        if (!swap.swap(obj, shadowClass)) {
            stats.swapFailed++;
            if (logSkip) {
                System.out.println("SWAP_FAIL source=" + sourceName + " class=" + cls.getName());
            }
            return Outcome.SWAP_FAILED;
        }
        stats.swapped++;
        return Outcome.SWAPPED;
    }

    public Stats swapAll(LiveInstanceSource source, boolean log) {
        return swapAll(source, log, 0, 0);
    }

    public Stats swapAll(LiveInstanceSource source, boolean log, int delayEvery, long delayMs) {
        long observed0 = stats.observed;
        long swapped0 = stats.swapped;
        long final0 = stats.skippedFinal;
        long shadow0 = stats.skippedAlreadyShadow;
        long mismatch0 = stats.skippedClassMismatch;
        long failed0 = stats.swapFailed;
        List<Object> snapshot = source.snapshot(targetClass);
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        long duplicates = 0;
        int index = 0;
        for (Object obj : snapshot) {
            if (seen.put(obj, Boolean.TRUE) != null) {
                duplicates++;
                continue;
            }
            process(obj, source.name(), log);
            if (delayEvery > 0 && delayMs > 0 && (++index % delayEvery) == 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (log) {
            System.out.println("SWAP_SOURCE name=" + source.name()
                    + " snapshot=" + snapshot.size() + " duplicates=" + duplicates
                    + " observed=" + (stats.observed - observed0)
                    + " swapped=" + (stats.swapped - swapped0)
                    + " skippedFinal=" + (stats.skippedFinal - final0)
                    + " skippedAlreadyShadow=" + (stats.skippedAlreadyShadow - shadow0)
                    + " skippedClassMismatch=" + (stats.skippedClassMismatch - mismatch0)
                    + " swapFailed=" + (stats.swapFailed - failed0));
        }
        return stats;
    }
}
