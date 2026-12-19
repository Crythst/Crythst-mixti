package io.mikaple.mixti.shadow.loaded;

import io.mikaple.mixti.MixtiException;
import io.mikaple.mixti.MixtiRuntime;
import io.mikaple.mixti.agent.MixtiAgent;
import io.mikaple.mixti.shadow.FastSideTable;
import io.mikaple.mixti.shadow.FastSideTableMode;
import io.mikaple.mixti.shadow.IdMode;
import io.mikaple.mixti.shadow.ModeSelector;
import io.mikaple.mixti.shadow.loaded.fixtures.*;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class Stage4LoadedSchemaTest {
    @Test
    void loadedSchemaMergesMixinsAccessorsInvokersNewPointsAndExplicitSwap() throws Exception {
        Stage4InstanceHolder.mainTargets.clear();
        Instrumentation inst = instrumentation();

        // Target is loaded and used BEFORE any loaded-schema mixin is registered.
        LoadedSchemaTarget original = new LoadedSchemaTarget(5);
        LoadedSchemaTarget second = new LoadedSchemaTarget(20);
        assertEquals(10, original.compute(5));
        assertEquals("old:x:5", original.greet("x"));
        assertEquals(5, original.getValue());
        LoadedSchemaNewPointCaller caller = new LoadedSchemaNewPointCaller();
        LoadedSchemaTarget preCallerInstance = caller.make(1);
        assertEquals(LoadedSchemaTarget.class, preCallerInstance.getClass());
        GetClassCheckUser getClassUser = new GetClassCheckUser();
        assertTrue(getClassUser.isExactTarget(original));

        Stage4InstanceHolder.mainTargets.add(original);
        Stage4InstanceHolder.mainTargets.add(second);
        Stage4InstanceHolder.mainTargets.add(preCallerInstance);
        int originalHash = System.identityHashCode(original);
        long originalSize = inst.getObjectSize(original);

        ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
        PrintStream oldErr = System.err;
        LoadedSchemaSession session;
        System.setErr(new PrintStream(capturedErr, true, StandardCharsets.UTF_8));
        try {
            session = LoadedSchemaRuntime.prepare(LoadedSchemaMixin.class, LoadedSchemaSecondMixin.class);
        } finally {
            System.setErr(oldErr);
        }
        String warningText = capturedErr.toString(StandardCharsets.UTF_8);
        System.out.println("STAGE4_GETCLASS_WARNING " + warningText.trim());
        assertTrue(warningText.contains("WARN getClass()==Target.class comparison in "
                        + GetClassCheckUser.class.getName() + ".isExactTarget"),
                "expected getClass warning, got: " + warningText);
        assertFalse(session.getClassWarnings().isEmpty());
        assertTrue(session.getClassWarnings().get(0).message().contains("GetClassCheckUser"));

        Class<?> shadow = session.shadowClass(LoadedSchemaTarget.class);
        assertEquals(LoadedSchemaTarget.class.getName() + "$$Mixti", shadow.getName());
        assertEquals(LoadedSchemaTarget.class, shadow.getSuperclass());
        assertEquals(0, shadow.getDeclaredFields().length);
        assertEquals(originalSize, inst.getObjectSize(KlassSwapEngine.allocateSample(shadow)));
        assertEquals(1, countLoadedClasses(inst, LoadedSchemaTarget.class.getName() + "$$Mixti"));
        assertNotNull(session.lastNewPointReport());
        assertTrue(session.lastNewPointReport().rewrittenSites() > 0);
        System.out.println("STAGE4_SESSION shadow=" + shadow.getName()
                + " newPointReport=" + session.lastNewPointReport()
                + " warnings=" + session.getClassWarnings().size());

        // Preparation alone must not auto-swap instances.
        assertSame(LoadedSchemaTarget.class, original.getClass());
        assertSame(LoadedSchemaTarget.class, second.getClass());
        assertSame(LoadedSchemaTarget.class, preCallerInstance.getClass());

        // Explicit batch swap converts already-existing loaded instances.
        LoadedSchemaSwapStats swapped = session.swapInstances(LoadedSchemaTarget.class);
        assertTrue(swapped.swapped >= 3, "expected existing instances swapped: " + swapped.summary());
        assertEquals(0, swapped.swapFailed);
        assertSame(shadow, original.getClass());
        assertSame(shadow, second.getClass());
        assertSame(shadow, preCallerInstance.getClass());

        // Swap preserves size, hash, fields and exposes merged interfaces/methods.
        assertEquals(originalSize, inst.getObjectSize(original));
        assertEquals(originalHash, System.identityHashCode(original));
        assertEquals(5, original.getValue());
        assertTrue(original instanceof LoadedSchemaApi);
        assertTrue(original instanceof LoadedSchemaSecondApi);
        LoadedSchemaApi api = (LoadedSchemaApi) original;
        LoadedSchemaSecondApi api2 = (LoadedSchemaSecondApi) original;
        assertEquals(50, api.getSecret());
        api.setSecret(77);
        assertEquals(77, api.getSecret());
        assertEquals(17, api.callHidden(4)); // hidden(4) = 4*3 + value(5)
        assertEquals(13, api.viaShadow(4)); // private @Shadow method: 4*2 + value(5)
        assertEquals(8, api.added(3));
        assertEquals(8, api2.twice(4));
        assertEquals("old:x:5!", original.greet("x"));
        assertEquals(45, original.compute(4));
        assertEquals(8, original.bump(3)); // value 5->8; sideCounter += 3
        assertEquals(3, api.sideCounter());
        assertEquals(3, FastSideTable.getSide(original,
                "io/mikaple/mixti/shadow/loaded/fixtures/LoadedSchemaMixin", "sideCounter"));
        assertEquals(0, IdMode.liveSlotCount());
        assertEquals(9, api.added(1));
        assertEquals(22, second.bump(2)); // value 20->22; independent sideCounter
        assertEquals(2, ((LoadedSchemaApi) second).sideCounter());
        assertEquals(3, api.sideCounter());

        // Loaded callers and target's own NEW points are rewritten to T$$Mixti.
        LoadedSchemaTarget made = caller.make(9);
        LoadedSchemaTarget factoryMade = LoadedSchemaTarget.create(4);
        LoadedSchemaTarget defaultMade = LoadedSchemaTarget.createDefault();
        LoadedSchemaTarget copied = original.copy();
        assertSame(shadow, made.getClass());
        assertSame(shadow, factoryMade.getClass());
        assertSame(shadow, defaultMade.getClass());
        assertSame(shadow, copied.getClass());
        assertEquals(7, defaultMade.getValue());
        assertEquals(70, ((LoadedSchemaApi) defaultMade).getSecret());
        assertEquals(9, made.getValue());
        assertEquals(10, ((LoadedSchemaApi) made).added(1));
        assertEquals("old:y:9!", made.greet("y"));
        assertEquals(29, made.compute(2));
        assertEquals(4, factoryMade.getValue());
        assertEquals(8, copied.getValue());

        // Reflection construction is explicitly not rewritten: remains T and is caught by a later batch swap.
        Constructor<LoadedSchemaTarget> ctor = LoadedSchemaTarget.class.getConstructor(int.class);
        LoadedSchemaTarget reflected = ctor.newInstance(11);
        assertSame(LoadedSchemaTarget.class, reflected.getClass());
        int reflectedHash = System.identityHashCode(reflected);
        Stage4InstanceHolder.mainTargets.add(reflected);
        LoadedSchemaSwapStats reflectedStats = session.swapInstances(LoadedSchemaTarget.class);
        assertEquals(1, reflectedStats.swapped, "reflected target should be captured by later swap");
        assertSame(shadow, reflected.getClass());
        assertEquals(reflectedHash, System.identityHashCode(reflected));
        assertEquals(11, reflected.getValue());
        assertEquals(110, ((LoadedSchemaApi) reflected).getSecret());
        assertEquals(12, ((LoadedSchemaApi) reflected).added(1));

        // Class loaded after rewriteNewPoints is a genuine missed NEW point; remains T then batch-swapped.
        Class<?> lateClass = Class.forName(
                "io.mikaple.mixti.shadow.loaded.fixtures.LateNewPointCaller");
        Object lateCaller = lateClass.getConstructor().newInstance();
        Method lateMake = lateClass.getMethod("make", int.class);
        LoadedSchemaTarget lateInstance = (LoadedSchemaTarget) lateMake.invoke(lateCaller, 13);
        assertSame(LoadedSchemaTarget.class, lateInstance.getClass());
        int lateHash = System.identityHashCode(lateInstance);
        Stage4InstanceHolder.mainTargets.add(lateInstance);
        LoadedSchemaSwapStats lateStats = session.swapInstances(LoadedSchemaTarget.class);
        assertEquals(1, lateStats.swapped, "late-loaded missed NEW point should be captured by later swap");
        assertSame(shadow, lateInstance.getClass());
        assertEquals(lateHash, System.identityHashCode(lateInstance));
        assertEquals(13, lateInstance.getValue());
        assertEquals(130, ((LoadedSchemaApi) lateInstance).getSecret());
        assertEquals(14, ((LoadedSchemaApi) lateInstance).added(1));

        // Idempotent integration regression: swapping already-shadow instances changes nothing.
        int hashBefore = System.identityHashCode(original);
        int sideBefore = api.sideCounter();
        int valueBefore = original.getValue();
        Class<?> classBefore = original.getClass();
        LoadedSchemaSwapStats idem = session.swapInstances(LoadedSchemaTarget.class);
        assertEquals(0, idem.swapped);
        assertTrue(idem.skippedAlreadyShadow >= 3, idem.summary());
        assertSame(classBefore, original.getClass());
        assertEquals(hashBefore, System.identityHashCode(original));
        assertEquals(sideBefore, api.sideCounter());
        assertEquals(valueBefore, original.getValue());

        // One merged shadow per target: a second prepare batch must be rejected.
        MixtiException again = assertThrows(MixtiException.class,
                () -> LoadedSchemaRuntime.prepare(LoadedSchemaSecondMixin.class));
        assertTrue(again.getMessage().contains("already generated"), again.getMessage());
    }

    @Test
    void finalTargetIsRejectedWithClearReasonAndUsesFastSideTableMode() {
        Stage4InstanceHolder.finalTargets.clear();
        Instrumentation inst = instrumentation();
        FinalLoadedTarget target = new FinalLoadedTarget();
        assertEquals(5, target.getSecret());
        Stage4InstanceHolder.finalTargets.add(target);

        ModeSelector.Selection selection = ModeSelector.select(FinalLoadedTarget.class, null, inst);
        assertEquals("fast-side-table", selection.selected());
        assertTrue(selection.mode() instanceof FastSideTableMode);
        FastSideTableMode.INSTANCE.set(target, "stage4", "field", 123);
        assertEquals(123, FastSideTableMode.INSTANCE.get(target, "stage4", "field"));

        MixtiException ex = assertThrows(MixtiException.class,
                () -> LoadedSchemaRuntime.prepare(FinalLoadedMixin.class));
        assertTrue(ex.getMessage().contains("final"), ex.getMessage());
        assertTrue(ex.getMessage().contains("FastSideTableMode"), ex.getMessage());
        assertSame(FinalLoadedTarget.class, target.getClass());
        assertEquals(5, target.getSecret());
    }

    @Test
    void finalizerTargetIsRejectedBeforeAnyShadowCreation() {
        Stage4InstanceHolder.finalizerTargets.clear();
        instrumentation();
        FinalizerLoadedTarget target = new FinalizerLoadedTarget();
        assertEquals(9, target.getSecret());
        Stage4InstanceHolder.finalizerTargets.add(target);

        MixtiException ex = assertThrows(MixtiException.class,
                () -> LoadedSchemaRuntime.prepare(FinalizerLoadedMixin.class));
        assertTrue(ex.getMessage().contains("finalizer"), ex.getMessage());
        assertTrue(ex.getMessage().contains("finalize"), ex.getMessage());
        assertTrue(ex.getMessage().contains("FinalizerBase"), ex.getMessage());
        assertSame(FinalizerLoadedTarget.class, target.getClass());
        assertEquals(9, target.getSecret());
    }

    private static Instrumentation instrumentation() {
        MixtiRuntime.bootstrap();
        Object value = System.getProperties().get(MixtiAgent.INSTRUMENTATION_KEY);
        assertTrue(value instanceof Instrumentation, "Mixti instrumentation not available");
        return (Instrumentation) value;
    }

    private static int countLoadedClasses(Instrumentation inst, String name) {
        int count = 0;
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c.getName().equals(name)) count++;
        }
        return count;
    }
}
