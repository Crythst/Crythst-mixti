package poc.shapes;

import jdk.internal.misc.Unsafe;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.management.ManagementFactory;

/** Minimal single-object old-generation swap + new-field write probe (task 1). */
public final class CrashMin {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static volatile Object holder;
    private static volatile Object sink;
    private static volatile boolean stopAlloc;

    private static long gcCount(String contains) {
        long t = 0;
        for (var b : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (b.getName().toLowerCase().contains(contains)) {
                long c = b.getCollectionCount();
                if (c > 0) t += c;
            }
        }
        return t;
    }

    private static void forceGc(int cycles) throws Exception {
        for (int i = 0; i < cycles; i++) {
            byte[] b = new byte[256 * 1024];
            sink = b;
            System.gc();
            Thread.sleep(30);
        }
    }

    private static void mark(String s) {
        System.out.println("MARK " + s + " minor=" + gcCount("minor") + " major=" + gcCount("major")
                + " all=" + gcCount(""));
        System.out.flush();
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "ext-young";
        boolean intMode = mode.equals("int");
        boolean swapOnly = mode.equals("swap-only");
        boolean writeNull = mode.equals("ext-null");
        Class<?> target = Class.forName("poc.shapes.AllIntShape");
        Class<?> shadow = Class.forName(intMode
                ? "poc.shapes.AllIntShapeIntShadow" : "poc.shapes.AllIntShapeShadow");
        String fieldName = intMode ? "$id" : "$ext";
        long fieldOffset = U.objectFieldOffset(shadow.getDeclaredField(fieldName));
        MethodHandles.Lookup lk = MethodHandles.privateLookupIn(shadow, MethodHandles.lookup());
        VarHandle refVh = intMode ? null : lk.findVarHandle(shadow, "$ext", Object.class);
        VarHandle intVh = intMode ? lk.findVarHandle(shadow, "$id", int.class) : null;
        System.out.println("CRASHMIN mode=" + mode + " target=" + target.getName()
                + " shadow=" + shadow.getName() + " fieldOffset=" + fieldOffset
                + " args=" + String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
        System.out.flush();
        Object obj = target.getConstructor().newInstance();
        holder = obj;
        // Promote as Target first.  Use the same style of GC cycles as the original 30-object probe,
        // plus a short allocation burst so generational ZGC actually runs young GCs.
        forceGc(4);
        Thread alloc = new Thread(() -> {
            long i = 0;
            while (!stopAlloc) {
                byte[] b = new byte[32 * 1024];
                b[(int) (i++ & (b.length - 1))] = (byte) i;
                sink = b;
                if ((i & 255) == 0) Thread.yield();
            }
        }, "min-alloc");
        alloc.setDaemon(true);
        alloc.start();
        long minor0 = gcCount("minor");
        long end = System.currentTimeMillis() + 2000;
        while (gcCount("minor") < minor0 + 4 && System.currentTimeMillis() < end) Thread.sleep(10);
        stopAlloc = true;
        alloc.join(2000);
        mark("promoted-before-swap class=" + obj.getClass().getName());
        var swap = poc.KlassSwap.create();
        System.out.println("MARK before-swap"); System.out.flush();
        boolean ok = swap.swap(obj, shadow);
        System.out.println("MARK after-swap ok=" + ok + " class=" + obj.getClass().getName()); System.out.flush();
        if (!swapOnly) {
            if (intMode) {
                intVh.set(obj, 42);
                System.out.println("MARK after-write int=42 raw=" + U.getInt(obj, fieldOffset)); System.out.flush();
            } else if (writeNull) {
                refVh.set(obj, null);
                System.out.println("MARK after-write null raw=" + U.getReference(obj, fieldOffset)); System.out.flush();
            } else {
                Object young = new Object();
                refVh.set(obj, young);
                System.out.println("MARK after-write young=" + young + " raw=" + U.getReference(obj, fieldOffset)); System.out.flush();
                young = null;
            }
        } else {
            mark("after-swap-no-write");
        }
        // Keep obj alive; now trigger allocation-driven minor GCs, then major GCs.
        stopAlloc = false;
        Thread alloc2 = new Thread(() -> {
            long i = 0;
            while (!stopAlloc) {
                byte[] b = new byte[32 * 1024];
                b[(int) (i++ & (b.length - 1))] = (byte) i;
                sink = b;
                if ((i & 255) == 0) Thread.yield();
            }
        }, "min-alloc2");
        alloc2.setDaemon(true);
        alloc2.start();
        System.out.println("MARK before-alloc-minor"); System.out.flush();
        Thread.sleep(1500);
        System.out.println("MARK after-alloc-minor"); System.out.flush();
        stopAlloc = true;
        alloc2.join(2000);
        mark("before-major-gc");
        forceGc(4);
        mark("after-major-gc class=" + obj.getClass().getName());
        System.out.println("CRASHMIN_DONE mode=" + mode);
        System.out.flush();
    }
}
