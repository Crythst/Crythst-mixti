package poc.stage3;

import io.mikaple.mixti.shadow.LiveInstanceSource;
import jdk.internal.misc.Unsafe;
import poc.Extra;
import poc.KlassSwap;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/** Stage 3 source/container, skip-reason statistics, idempotence and weak-cleanup validation. */
public final class Stage3SourcesMain {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static volatile Object garbageSink;

    private record State(Class<?> cls, int size, int hash, Stage3Util.Fields fields) {
    }

    private Stage3SourcesMain() {
    }

    public static void main(String[] args) throws Exception {
        Instrumentation inst = (Instrumentation) System.getProperties().get("poc.instrumentation");
        if (inst == null) throw new IllegalStateException("missing Instrumentation");
        System.out.println("STAGE3_SOURCES_START jdk=" + System.getProperty("java.version")
                + " args=" + String.join(" ", java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()));
        Class<?> target = Class.forName("poc.stage3.Stage3Target");
        byte[] bytes = readResource("/poc/stage3/Stage3TargetShadow.class");
        Class<?> shadow = MethodHandles.privateLookupIn(target, MethodHandles.lookup()).defineClass(bytes);
        check(shadow.getSuperclass() == target, "shadow superclass mismatch");
        check(shadow.getDeclaredFields().length == 0, "shadow must declare no fields");
        int targetSize = Stage3Util.size(inst, target.getConstructor().newInstance());
        int shadowSize = Stage3Util.size(inst, shadow.getConstructor().newInstance());
        check(targetSize == shadowSize, "target/shadow size mismatch " + targetSize + " vs " + shadowSize);
        System.out.println("STAGE3_SOURCES_LAYOUT targetSize=" + targetSize + " shadowSize=" + shadowSize
                + " shadowDeclaredFields=" + shadow.getDeclaredFields().length);

        NestedContainer levelContainer = new NestedContainer();
        ChunkedContainer entityContainer = new ChunkedContainer(8);
        WeakReferenceContainer blockContainer = new WeakReferenceContainer();
        LevelLiveInstanceSource levelSource = new LevelLiveInstanceSource(levelContainer);
        EntityLiveInstanceSource entitySource = new EntityLiveInstanceSource(entityContainer);
        BlockEntityLiveInstanceSource blockSource = new BlockEntityLiveInstanceSource(blockContainer);

        List<Object> active = new ArrayList<>();
        List<State> states = new ArrayList<>();
        // 2 main targets per source, spread across nested/chunked/weak containers.
        int seed = 1;
        for (int i = 0; i < 2; i++) {
            Stage3Target o = new Stage3Target();
            Stage3Util.setInitial(o, seed++);
            levelContainer.add("chunk-" + i, o);
            active.add(o);
            states.add(capture(inst, o));
        }
        for (int i = 0; i < 2; i++) {
            Stage3Target o = new Stage3Target();
            Stage3Util.setInitial(o, seed++);
            entityContainer.add(o);
            active.add(o);
            states.add(capture(inst, o));
        }
        for (int i = 0; i < 2; i++) {
            Stage3Target o = new Stage3Target();
            Stage3Util.setInitial(o, seed++);
            blockContainer.add(o);
            active.add(o);
            states.add(capture(inst, o));
        }
        // Skip-reason fixtures.
        Stage3FinalTarget finalObj = new Stage3FinalTarget();
        Stage3Util.setInitial(finalObj, seed++);
        levelContainer.add("chunk-special", finalObj);
        active.add(finalObj);
        states.add(capture(inst, finalObj));

        Stage3OtherTarget otherObj = new Stage3OtherTarget();
        Stage3Util.setInitial(otherObj, seed++);
        entityContainer.add(otherObj);
        active.add(otherObj);
        states.add(capture(inst, otherObj));

        Stage3Target preTarget = new Stage3Target();
        Stage3Util.setInitial(preTarget, seed++);
        KlassSwap swap = KlassSwap.create();
        check(swap.swap(preTarget, shadow), "pre-swap setup failed");
        Stage3Util.Fields preFields = preTarget instanceof Stage3Target ? Stage3Util.read(preTarget) : null;
        int preHash = System.identityHashCode(preTarget);
        int preSize = Stage3Util.size(inst, preTarget);
        blockContainer.add(preTarget);
        active.add(preTarget);
        states.add(new State(shadow, preSize, preHash, preFields));

        LiveInstanceSource[] sources = {levelSource, entitySource, blockSource};
        int totalSourceCount = 0;
        IdentityHashMap<Object, Boolean> union = new IdentityHashMap<>();
        for (LiveInstanceSource source : sources) {
            List<Object> snap = source.snapshot(target);
            System.out.println("STAGE3_SOURCE_COUNT name=" + source.name() + " count=" + snap.size());
            totalSourceCount += snap.size();
            for (Object o : snap) {
                check(union.put(o, Boolean.TRUE) == null, "duplicate object across sources");
            }
        }
        check(totalSourceCount == 9, "expected 9 objects from sources, got " + totalSourceCount);

        LiveInstanceSwapper swapper = new LiveInstanceSwapper(target, shadow, swap);
        for (LiveInstanceSource source : sources) {
            swapper.swapAll(source, true);
        }
        LiveInstanceSwapper.Stats stats = swapper.stats();
        System.out.println("SWAP_TOTAL " + stats.summary());
        check(stats.observed == 9, "observed mismatch " + stats.observed);
        check(stats.swapped == 6, "swapped mismatch " + stats.swapped);
        check(stats.skippedFinal == 1, "skippedFinal mismatch " + stats.skippedFinal);
        check(stats.skippedClassMismatch == 1, "skippedClassMismatch mismatch " + stats.skippedClassMismatch);
        check(stats.skippedAlreadyShadow == 1, "skippedAlreadyShadow mismatch " + stats.skippedAlreadyShadow);
        check(stats.swapFailed == 0, "swapFailed mismatch " + stats.swapFailed);

        // Verify every object state after first pass.
        for (int i = 0; i < active.size(); i++) {
            Object o = active.get(i);
            State before = states.get(i);
            State now = capture(inst, o);
            check(now.size == before.size, "size changed for " + before.cls.getName());
            check(now.hash == before.hash, "hash changed for " + before.cls.getName());
            check(Stage3Util.fieldsEqual(now.fields, before.fields), "fields changed for " + before.cls.getName());
            if (o == finalObj) {
                check(o.getClass() == Stage3FinalTarget.class, "final object class changed");
            } else if (o == otherObj) {
                check(o.getClass() == Stage3OtherTarget.class, "other object class changed");
            } else {
                check(o.getClass() == shadow, "target object was not swapped to shadow");
                check("new".equals(((Stage3Target) o).hello()), "swapped method hello not new");
                check(o instanceof Extra, "swapped object lacks Extra");
            }
        }

        // Idempotence: second pass over all sources must swap nothing and change nothing.
        List<State> beforeSecond = new ArrayList<>();
        for (Object o : active) beforeSecond.add(capture(inst, o));
        for (LiveInstanceSource source : sources) {
            swapper.swapAll(source, true);
        }
        System.out.println("SWAP_TOTAL_AFTER_SECOND_PASS " + stats.summary());
        check(stats.swapped == 6, "second pass swapped objects");
        check(stats.skippedAlreadyShadow == 1 + 7, "second pass already-shadow count mismatch "
                + stats.skippedAlreadyShadow);
        for (int i = 0; i < active.size(); i++) {
            State after = capture(inst, active.get(i));
            State before = beforeSecond.get(i);
            check(after.cls == before.cls && after.size == before.size && after.hash == before.hash
                            && Stage3Util.fieldsEqual(after.fields, before.fields),
                    "idempotence pass changed state for " + before.cls.getName());
        }
        // Direct idempotence call on already-shadow objects.
        long shadowBefore = stats.skippedAlreadyShadow;
        for (int i = 0; i < 6; i++) {
            Object o = active.get(i);
            State before = capture(inst, o);
            LiveInstanceSwapper.Outcome outcome = swapper.process(o, "idempotence-direct", true);
            check(outcome == LiveInstanceSwapper.Outcome.SKIP_ALREADY_SHADOW, "expected SKIP_ALREADY_SHADOW");
            State after = capture(inst, o);
            check(after.cls == before.cls && after.size == before.size && after.hash == before.hash
                            && Stage3Util.fieldsEqual(after.fields, before.fields),
                    "direct idempotence changed state");
        }
        check(stats.skippedAlreadyShadow == shadowBefore + 6, "direct idempotence count mismatch");
        System.out.println("STAGE3_IDEMPOTENCE_PASS swapped=" + stats.swapped
                + " skippedAlreadyShadow=" + stats.skippedAlreadyShadow);

        // Weak-reference container cleanup with an object not retained by active.
        int weakExpungedBefore = (int) blockContainer.expungedCount();
        int weakSizeBefore = blockContainer.size();
        Stage3Target temp = new Stage3Target();
        Stage3Util.setInitial(temp, 9999);
        WeakReference<Object> tempWeak = new WeakReference<>(temp);
        blockContainer.add(temp);
        int weakSizeWithTemp = blockContainer.size();
        temp = null;
        long deadline = System.currentTimeMillis() + 5000;
        while (tempWeak.get() != null && System.currentTimeMillis() < deadline) {
            forceGcCycles(1);
        }
        check(tempWeak.get() == null, "weak container temp object was not collected");
        blockSource.snapshot(target); // triggers blockContainer.expunge via iterator/source
        int weakExpungedAfter = (int) blockContainer.expungedCount();
        int weakSizeAfter = blockContainer.size();
        System.out.println("SOURCE_WEAK_CLEANUP sizeBefore=" + weakSizeBefore
                + " sizeWithTemp=" + weakSizeWithTemp + " sizeAfter=" + weakSizeAfter
                + " expungedBefore=" + weakExpungedBefore + " expungedAfter=" + weakExpungedAfter);
        check(weakSizeWithTemp > weakSizeBefore, "weak entry not added");
        check(weakExpungedAfter > weakExpungedBefore, "weak entry was not expunged");
        check(weakSizeAfter < weakSizeWithTemp, "weak size did not decrease");
        System.out.println("STAGE3_SOURCES_PASS");
    }

    private static State capture(Instrumentation inst, Object o) {
        return new State(o.getClass(), Stage3Util.size(inst, o), System.identityHashCode(o), Stage3Util.read(o));
    }

    private static void forceGcCycles(int cycles) throws Exception {
        for (int i = 0; i < cycles; i++) {
            for (int j = 0; j < 8; j++) {
                byte[] b = new byte[32 * 1024];
                b[0] = (byte) (i + j);
                garbageSink = b;
            }
            System.gc();
            Thread.sleep(20);
        }
    }

    private static byte[] readResource(String name) throws Exception {
        try (InputStream in = Stage3SourcesMain.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("missing " + name);
            return in.readAllBytes();
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            System.out.println("SEVERE_DEFECT stage3-sources: " + msg);
            System.out.flush();
            throw new AssertionError(msg);
        }
    }
}
