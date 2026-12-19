package poc.stage3;

import jdk.internal.misc.Unsafe;
import poc.KlassSwap;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/** Records calls already executing on the stack at swap instant versus calls after swap. */
public final class Stage3InflightMain {
    private static final Unsafe U = Unsafe.getUnsafe();

    private Stage3InflightMain() {
    }

    public static void main(String[] args) throws Exception {
        int attempts = args.length > 0 ? Integer.parseInt(args[0]) : 50;
        Instrumentation inst = (Instrumentation) System.getProperties().get("poc.instrumentation");
        if (inst == null) throw new IllegalStateException("missing Instrumentation");
        System.out.println("INFLIGHT_START jdk=" + System.getProperty("java.version") + " attempts=" + attempts
                + " args=" + String.join(" ", java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()));
        Class<?> target = Class.forName("poc.stage3.Stage3Target");
        byte[] bytes = readResource("/poc/stage3/Stage3TargetShadow.class");
        Class<?> shadow = MethodHandles.privateLookupIn(target, MethodHandles.lookup()).defineClass(bytes);
        check(shadow.getDeclaredFields().length == 0, "shadow declares fields");
        int targetSize = Stage3Util.size(inst, target.getConstructor().newInstance());
        check(targetSize == Stage3Util.size(inst, shadow.getConstructor().newInstance()), "size mismatch");
        Method inFlight = target.getMethod("inFlightBehavior");
        KlassSwap swap = KlassSwap.create();
        int firstOld = 0, firstNew = 0, firstOther = 0;
        int secondOld = 0, secondNew = 0, secondOther = 0;
        int fieldBad = 0, sizeBad = 0, hashBad = 0, classBad = 0, threadBad = 0;
        List<String> samples = new ArrayList<>();
        for (int i = 0; i < attempts; i++) {
            Stage3Target obj = new Stage3Target();
            Stage3Util.Fields fields = Stage3Util.setInitial(obj, 5000 + i);
            int hash = System.identityHashCode(obj);
            Stage3Gate.reset();
            AtomicReference<Object> result = new AtomicReference<>();
            AtomicReference<Throwable> error = new AtomicReference<>();
            CountDownLatch finished = new CountDownLatch(1);
            Thread t = new Thread(() -> {
                try {
                    result.set(inFlight.invoke(obj));
                } catch (Throwable e) {
                    error.set(e);
                } finally {
                    finished.countDown();
                }
            }, "inflight-" + i);
            t.start();
            if (!Stage3Gate.awaitEntered(3000)) {
                Stage3Gate.release();
                t.join(3000);
                check(false, "old method did not reach in-flight gate at attempt " + i);
            }
            check(obj.getClass() == target, "object already swapped before gate");
            check(swap.swap(obj, shadow), "inflight swap failed");
            if (obj.getClass() != shadow) classBad++;
            if (Stage3Util.size(inst, obj) != targetSize) sizeBad++;
            if (System.identityHashCode(obj) != hash) hashBad++;
            if (!Stage3Util.fieldsEqual(Stage3Util.read(obj), fields)) fieldBad++;
            Stage3Gate.release();
            finished.await();
            t.join(3000);
            if (error.get() != null) {
                threadBad++;
                error.get().printStackTrace(System.out);
            }
            String first = String.valueOf(result.get());
            if ("old".equals(first)) firstOld++; else if ("new".equals(first)) firstNew++; else {
                firstOther++;
            }
            String second = String.valueOf(inFlight.invoke(obj));
            if ("old".equals(second)) secondOld++; else if ("new".equals(second)) secondNew++; else {
                secondOther++;
            }
            if (Stage3Util.size(inst, obj) != targetSize) sizeBad++;
            if (System.identityHashCode(obj) != hash) hashBad++;
            if (!Stage3Util.fieldsEqual(Stage3Util.read(obj), fields)) fieldBad++;
            if (samples.size() < 5) {
                samples.add("attempt=" + i + " hash=" + hash + " first=" + first + " second=" + second
                        + " class=" + obj.getClass().getName());
            }
        }
        for (String s : samples) System.out.println("INFLIGHT_SAMPLE " + s);
        System.out.println("INFLIGHT_RESULT attempts=" + attempts
                + " first[old=" + firstOld + ",new=" + firstNew + ",other=" + firstOther + "]"
                + " second[old=" + secondOld + ",new=" + secondNew + ",other=" + secondOther + "]"
                + " fieldBad=" + fieldBad + " sizeBad=" + sizeBad + " hashBad=" + hashBad
                + " classBad=" + classBad + " threadBad=" + threadBad);
        check(firstOld == attempts && firstNew == 0 && firstOther == 0
                && secondNew == attempts && secondOld == 0 && secondOther == 0
                && fieldBad == 0 && sizeBad == 0 && hashBad == 0 && classBad == 0 && threadBad == 0,
                "in-flight result mismatch");
        System.out.println("INFLIGHT_PASS");
    }

    private static byte[] readResource(String name) throws Exception {
        try (InputStream in = Stage3InflightMain.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("missing " + name);
            return in.readAllBytes();
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            System.out.println("SEVERE_DEFECT stage3-inflight: " + msg);
            System.out.flush();
            throw new AssertionError(msg);
        }
    }
}
