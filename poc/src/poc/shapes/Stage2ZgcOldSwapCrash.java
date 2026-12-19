package poc.shapes;

import io.mikaple.mixti.shadow.ExtMode;
import io.mikaple.mixti.shadow.FieldLayoutProbe;
import poc.KlassSwap;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;

/**
 * Minimal reproducer for the Stage 2 ZGC old-generation class-swap finding:
 * an object promoted as Target, then klass-swapped to Shadow (which adds a
 * reference field $ext), crashes the ZGC old worker once $ext holds a young
 * object under concurrent ZGC cycles. This crash is timing-sensitive (observed
 * in 4 of 5 runs), so absence of a crash in one run does not mean the path is safe.
 *
 * Repro:
 *   java -javaagent:poc/build/poc-agent.jar \
 *        --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
 *        -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05 \
 *        -XX:ObjectAlignmentInBytes=32 \
 *        -cp <poc/build/classes>:<build/classes/java/main> \
 *        poc.shapes.Stage2ZgcOldSwapCrash
 */
public final class Stage2ZgcOldSwapCrash {
    private static volatile Object sink;

    private Stage2ZgcOldSwapCrash() {
    }

    private static void forceGc() throws Exception {
        for (int i = 0; i < 4; i++) {
            byte[] b = new byte[256 * 1024];
            sink = b;
            System.gc();
            Thread.sleep(30);
        }
    }

    public static void main(String[] args) throws Exception {
        Instrumentation inst = (Instrumentation) System.getProperties().get("poc.instrumentation");
        Class<?> target = Class.forName("poc.shapes.AllIntShape");
        byte[] bytes;
        try (InputStream in = Stage2ZgcOldSwapCrash.class
                .getResourceAsStream("/poc/shapes/AllIntShapeShadow.class")) {
            bytes = in.readAllBytes();
        }
        Class<?> shadow = MethodHandles.privateLookupIn(target, MethodHandles.lookup()).defineClass(bytes);
        FieldLayoutProbe.LayoutInfo layout = FieldLayoutProbe.probe(target, shadow, inst);
        System.out.println("layout=" + layout.describe());
        KlassSwap swap = KlassSwap.create();
        ExtMode ext = new ExtMode(shadow, layout.extOffset());
        Object[] objects = new Object[30];
        for (int i = 0; i < objects.length; i++) {
            objects[i] = target.getConstructor().newInstance();
        }
        forceGc(); // promote as Target (old generation)
        System.out.println("promoted as target");
        for (Object obj : objects) {
            if (!swap.swap(obj, shadow)) {
                throw new IllegalStateException("swap failed");
            }
        }
        Thread allocator = new Thread(() -> {
            long i = 0;
            while (true) {
                byte[] junk = new byte[32 * 1024];
                sink = junk;
                if ((++i & 7) == 0) {
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "stage2-crash-allocator");
        allocator.setDaemon(true);
        allocator.start();
        final class Payload {
            int tag = 42;
        }
        for (Object obj : objects) {
            ext.set(obj, "stage2", "value", new Payload());
        }
        Thread.sleep(500);
        for (int i = 0; i < 4; i++) {
            System.gc();
            Thread.sleep(30);
        }
        System.out.println("completed without crash");
    }
}
