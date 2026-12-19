package poc.stage3;

import io.mikaple.mixti.shadow.FastSideTable;
import io.mikaple.mixti.shadow.FastSideTableMode;
import io.mikaple.mixti.shadow.IdMode;
import io.mikaple.mixti.shadow.LiveInstanceSource;
import jdk.internal.misc.Unsafe;
import poc.Extra;
import poc.KlassSwap;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Stage 3 soak: JDK27 compact + ZGC, >=30 minutes create/swap/discard/GC with periodic full assertions. */
public final class Stage3SoakMain {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static volatile Object garbageSink;

    private record Tracked(Object obj, int hash, Stage3Util.Fields fields, int size, int kind) {
    }

    private Stage3SoakMain() {
    }

    public static void main(String[] args) throws Exception {
        int durationSec = args.length > 0 ? Integer.parseInt(args[0]) : 1800;
        int batchSize = args.length > 1 ? Integer.parseInt(args[1]) : 100;
        int activeBatches = args.length > 2 ? Integer.parseInt(args[2]) : 5;
        long cycleSleepMs = args.length > 3 ? Long.parseLong(args[3]) : 500L;
        long durationNs = durationSec * 1_000_000_000L;
        Instrumentation inst = (Instrumentation) System.getProperties().get("poc.instrumentation");
        if (inst == null) throw new IllegalStateException("missing Instrumentation");
        System.out.println("SOAK_START jdk=" + System.getProperty("java.version")
                + " durationSec=" + durationSec + " batchSize=" + batchSize
                + " activeBatches=" + activeBatches + " cycleSleepMs=" + cycleSleepMs
                + " args=" + String.join(" ", java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()));
        Class<?> target = Class.forName("poc.stage3.Stage3Target");
        byte[] bytes = readResource("/poc/stage3/Stage3TargetShadow.class");
        Class<?> shadow = MethodHandles.privateLookupIn(target, MethodHandles.lookup()).defineClass(bytes);
        check(shadow.getSuperclass() == target, "shadow superclass mismatch");
        check(shadow.getDeclaredFields().length == 0, "shadow declares fields");
        int targetSize = Stage3Util.size(inst, target.getConstructor().newInstance());
        check(targetSize == Stage3Util.size(inst, shadow.getConstructor().newInstance()), "size mismatch");
        int shadowClassesBaseline = Stage3Util.countShadowClasses(inst, "poc.stage3.Stage3TargetShadow");
        check(shadowClassesBaseline == 1, "expected exactly one Stage3TargetShadow class, got " + shadowClassesBaseline);

        NestedContainer levelContainer = new NestedContainer();
        ChunkedContainer entityContainer = new ChunkedContainer(16);
        WeakReferenceContainer blockContainer = new WeakReferenceContainer();
        LevelLiveInstanceSource levelSource = new LevelLiveInstanceSource(levelContainer);
        EntityLiveInstanceSource entitySource = new EntityLiveInstanceSource(entityContainer);
        BlockEntityLiveInstanceSource blockSource = new BlockEntityLiveInstanceSource(blockContainer);
        List<LiveInstanceSource> sources = List.of(levelSource, entitySource, blockSource);
        KlassSwap swap = KlassSwap.create();
        LiveInstanceSwapper swapper = new LiveInstanceSwapper(target, shadow, swap);

        List<Tracked> active = new ArrayList<>();
        ArrayDeque<List<Tracked>> batches = new ArrayDeque<>();
        List<WeakReference<Object>> discardedWeak = new ArrayList<>();
        long weakDiscardCleared = 0;

        AtomicBoolean stopAlloc = new AtomicBoolean(false);
        Thread allocator = new Thread(() -> {
            long iter = 0;
            while (!stopAlloc.get()) {
                try {
                    byte[] junk = new byte[32 * 1024];
                    junk[(int) (iter++ & (junk.length - 1))] = (byte) iter;
                    garbageSink = junk;
                    if ((iter & 255) == 0) Thread.yield();
                } catch (OutOfMemoryError e) {
                    Thread.yield();
                }
            }
        }, "soak-alloc");
        allocator.setDaemon(true);
        allocator.start();

        long startNs = System.nanoTime();
        long startGc = Stage3Util.gcCount();
        long lastProgressNs = startNs;
        long startRss = Stage3Util.rssKb();
        long peakRss = startRss;
        long created = 0, discarded = 0, assertions = 0, sourceChecks = 0;
        long silentLoss = 0, fieldBad = 0, hashBad = 0, sizeBad = 0, methodBad = 0, sourceMissing = 0;
        long cycles = 0;
        long lastGc = Stage3Util.gcCount();
        long assertionsSinceProgress = 0;

        while (System.nanoTime() - startNs < durationNs) {
            cycles++;
            // 1) Create a new batch of targets, distribute across three self-built containers.
            List<Tracked> batch = new ArrayList<>(batchSize);
            for (int j = 0; j < batchSize; j++) {
                long seedLong = created + 1;
                int seed = (int) (seedLong * 2654435761L);
                Stage3Target o = new Stage3Target();
                Stage3Util.Fields fields = Stage3Util.setInitial(o, seed);
                int hash = System.identityHashCode(o);
                int size = Stage3Util.size(inst, o);
                if (size != targetSize) severe("size changed right after creation " + size + " vs " + targetSize);
                int kind = (int) (created % 3);
                if (kind == 0) {
                    levelContainer.add("chunk-" + (created % 16), o);
                } else if (kind == 1) {
                    entityContainer.add(o);
                } else {
                    blockContainer.add(o);
                }
                // Exercise the weak side-table path on the same objects (FastSideTableMode).
                FastSideTableMode.INSTANCE.set(o, "stage3", "meta", fields.token());
                Tracked t = new Tracked(o, hash, fields, size, kind);
                active.add(t);
                batch.add(t);
                created++;
            }
            batches.add(batch);

            // 2) Swap only through LiveInstanceSource snapshots + ordinary references.
            long swappedBefore = swapper.stats().swapped;
            for (LiveInstanceSource source : sources) {
                swapper.swapAll(source, false);
            }
            KlassSwap.clearBarrierRef();
            long swappedNow = swapper.stats().swapped - swappedBefore;
            if (swappedNow != batchSize) {
                severe("swapped delta mismatch cycle=" + cycles + " expected=" + batchSize + " actual=" + swappedNow);
            }

            // 3) Full periodic assertion over all active objects (also runs each cycle).
            for (Tracked t : active) {
                assertions++;
                assertionsSinceProgress++;
                Object o = t.obj;
                if (o.getClass() != shadow) {
                    silentLoss++;
                    severe("silent loss/class mismatch cycle=" + cycles + " class=" + o.getClass().getName());
                }
                if (Stage3Util.size(inst, o) != targetSize) {
                    sizeBad++;
                    severe("size changed cycle=" + cycles + " expected=" + targetSize
                            + " actual=" + Stage3Util.size(inst, o));
                }
                if (System.identityHashCode(o) != t.hash) {
                    hashBad++;
                    severe("identityHashCode changed cycle=" + cycles + " expected=" + t.hash
                            + " actual=" + System.identityHashCode(o));
                }
                Stage3Util.Fields now = Stage3Util.read(o);
                if (!Stage3Util.fieldsEqual(now, t.fields)) {
                    fieldBad++;
                    severe("field values changed cycle=" + cycles + " expected=" + t.fields.describe()
                            + " actual=" + now.describe());
                }
                try {
                    if (!"new".equals(((Stage3Target) o).hello())
                            || !"new-sync".equals(((Stage3Target) o).syncHello())
                            || !(o instanceof Extra)) {
                        methodBad++;
                        severe("method/interface mismatch cycle=" + cycles);
                    }
                } catch (Throwable e) {
                    methodBad++;
                    throw e;
                }
                Object meta = FastSideTableMode.INSTANCE.get(o, "stage3", "meta");
                if (meta != t.fields.token()) {
                    fieldBad++;
                    severe("FastSideTable value mismatch cycle=" + cycles);
                }
            }

            // 4) Discard oldest batch beyond active window; remove strong container refs.
            while (batches.size() > activeBatches) {
                List<Tracked> old = batches.pollFirst();
                for (Tracked t : old) {
                    if (t.kind == 0) levelContainer.removeByIdentity(t.obj);
                    else if (t.kind == 1) entityContainer.removeByIdentity(t.obj);
                    // kind == 2 stays only as a WeakReference in BlockEntity container.
                    discardedWeak.add(new WeakReference<>(t.obj));
                    discarded++;
                }
                active.subList(0, old.size()).clear();
            }
            // Clean up cleared discard weak refs and track reclamation.
            if (!discardedWeak.isEmpty()) {
                Iterator<WeakReference<Object>> it = discardedWeak.iterator();
                while (it.hasNext()) {
                    if (it.next().get() == null) {
                        it.remove();
                        weakDiscardCleared++;
                    }
                }
            }

            // 5) Periodically force major GC (allocator triggers ZGC cycles continuously).
            if ((cycles % 5) == 0) {
                System.gc();
            }
            if ((cycles % 30) == 0) {
                // Source coverage check: every active object must still be visible via a source.
                java.util.IdentityHashMap<Object, Boolean> activeIds = new java.util.IdentityHashMap<>();
                for (Tracked t : active) activeIds.put(t.obj, Boolean.TRUE);
                java.util.IdentityHashMap<Object, Boolean> seen = new java.util.IdentityHashMap<>();
                for (LiveInstanceSource source : sources) {
                    for (Object o : source.snapshot(target)) seen.put(o, Boolean.TRUE);
                }
                long missing = 0;
                for (Tracked t : active) if (!seen.containsKey(t.obj)) missing++;
                sourceMissing += missing;
                sourceChecks++;
                if (missing > 0) {
                    severe("source missing active objects cycle=" + cycles + " missing=" + missing);
                }
            }
            long nowNs = System.nanoTime();
            if (nowNs - lastProgressNs >= 30_000_000_000L) {
                lastProgressNs = nowNs;
                long rss = Stage3Util.rssKb();
                if (rss > peakRss) peakRss = rss;
                long fastKeys = FastSideTable.liveKeyCount();
                blockContainer.expunge();
                System.out.println("SOAK_PROGRESS elapsedSec=" + ((nowNs - startNs) / 1_000_000_000L)
                        + " cycles=" + cycles + " created=" + created + " discarded=" + discarded
                        + " active=" + active.size() + " swappedTotal=" + swapper.stats().swapped
                        + " skippedAlreadyShadow=" + swapper.stats().skippedAlreadyShadow
                        + " assertions=" + assertions + " silentLoss=" + silentLoss
                        + " gc=" + Stage3Util.gcCount() + " minorGc=" + Stage3Util.minorGcCount()
                        + " majorGc=" + Stage3Util.majorGcCount()
                        + " rssKb=" + rss + " peakRssKb=" + peakRss
                        + " fastKeys=" + fastKeys + " weakBlockSize=" + blockContainer.size()
                        + " weakExpunged=" + blockContainer.expungedCount()
                        + " weakDiscardPending=" + discardedWeak.size()
                        + " weakDiscardCleared=" + weakDiscardCleared
                        + " idSlots=" + IdMode.liveSlotCount()
                        + " shadowClasses=" + Stage3Util.countShadowClasses(inst, "poc.stage3.Stage3TargetShadow"));
                System.out.flush();
            }
            if (cycleSleepMs > 0) Thread.sleep(cycleSleepMs);
        }
        long elapsedNs = System.nanoTime() - startNs;
        long elapsedSec = elapsedNs / 1_000_000_000L;
        if (elapsedSec < durationSec) severe("soak ended early elapsedSec=" + elapsedSec + " required=" + durationSec);
        check(shadowClassesBaseline == Stage3Util.countShadowClasses(inst, "poc.stage3.Stage3TargetShadow"),
                "shadow class count changed during soak");
        check(sourceMissing == 0 && silentLoss == 0 && fieldBad == 0 && hashBad == 0 && sizeBad == 0
                && methodBad == 0, "soak assertion counters non-zero");

        // Final cleanup/leak checks: drop all live objects and containers, collect, expunge weak tables.
        stopAlloc.set(true);
        allocator.join(3000);
        for (Tracked t : active) {
            if (t.kind == 0) levelContainer.removeByIdentity(t.obj);
            else if (t.kind == 1) entityContainer.removeByIdentity(t.obj);
            discardedWeak.add(new WeakReference<>(t.obj));
        }
        active.clear();
        batches.clear();
        KlassSwap.clearBarrierRef();
        long cleanupDeadline = System.currentTimeMillis() + 15_000;
        int finalFastKeys = -1;
        int finalWeakSize = -1;
        while (System.currentTimeMillis() < cleanupDeadline) {
            System.gc();
            Thread.sleep(50);
            finalFastKeys = FastSideTable.liveKeyCount();
            finalWeakSize = blockContainer.size(); // expunge via source snapshot below too
            for (LiveInstanceSource source : sources) source.snapshot(target);
            finalWeakSize = blockContainer.size();
            // drop cleared discard weak refs
            Iterator<WeakReference<Object>> it = discardedWeak.iterator();
            while (it.hasNext()) {
                if (it.next().get() == null) { it.remove(); weakDiscardCleared++; }
            }
            if (finalFastKeys == 0 && finalWeakSize == 0 && discardedWeak.isEmpty()) break;
        }
        finalFastKeys = FastSideTable.liveKeyCount();
        for (LiveInstanceSource source : sources) source.snapshot(target);
        finalWeakSize = blockContainer.size();
        long idSlots = IdMode.liveSlotCount();
        int shadowClasses = Stage3Util.countShadowClasses(inst, "poc.stage3.Stage3TargetShadow");
        long finalRss = Stage3Util.rssKb();
        if (finalRss > peakRss) peakRss = finalRss;
        long gcEnd = Stage3Util.gcCount();
        System.out.println("SOAK_FINAL elapsedSec=" + elapsedSec + " cycles=" + cycles
                + " created=" + created + " swapped=" + swapper.stats().swapped
                + " skippedFinal=" + swapper.stats().skippedFinal
                + " skippedAlreadyShadow=" + swapper.stats().skippedAlreadyShadow
                + " skippedClassMismatch=" + swapper.stats().skippedClassMismatch
                + " swapFailed=" + swapper.stats().swapFailed
                + " discarded=" + discarded + " assertions=" + assertions
                + " singleFullAssertions=" + assertions
                + " silentLoss=" + silentLoss + " fieldBad=" + fieldBad + " hashBad=" + hashBad
                + " sizeBad=" + sizeBad + " methodBad=" + methodBad + " sourceChecks=" + sourceChecks
                + " sourceMissing=" + sourceMissing
                + " fastKeys=" + finalFastKeys + " weakBlockSize=" + finalWeakSize
                + " weakBlockExpunged=" + blockContainer.expungedCount()
                + " weakDiscardPending=" + discardedWeak.size()
                + " weakDiscardCleared=" + weakDiscardCleared
                + " idSlots=" + idSlots + " shadowClasses=" + shadowClasses
                + " gcStart=" + startGc + " gcEnd=" + gcEnd
                + " rssStartKb=" + startRss + " rssPeakKb=" + peakRss + " rssEndKb=" + finalRss);
        check(finalFastKeys == 0, "FastSideTable weak key leak: " + finalFastKeys);
        check(finalWeakSize == 0, "BlockEntity weak reference table leak: " + finalWeakSize);
        check(discardedWeak.isEmpty(), "discard weak refs not reclaimed: " + discardedWeak.size());
        check(idSlots == 0, "IdMode slot leak: " + idSlots);
        check(shadowClasses == 1, "shadow class count changed: " + shadowClasses);
        System.out.println("SOAK_PASS elapsedSec=" + elapsedSec + " created=" + created
                + " swapped=" + swapper.stats().swapped + " silentLoss=" + silentLoss
                + " assertions=" + assertions + " weakDiscardCleared=" + weakDiscardCleared);
        System.out.flush();
    }

    private static byte[] readResource(String name) throws Exception {
        try (InputStream in = Stage3SoakMain.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("missing " + name);
            return in.readAllBytes();
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) severe(msg);
    }

    private static void severe(String msg) {
        String text = "SEVERE_DEFECT stage3-soak: " + msg;
        System.out.println(text);
        System.out.flush();
        throw new AssertionError(text);
    }
}
