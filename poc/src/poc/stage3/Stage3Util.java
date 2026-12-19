package poc.stage3;

import jdk.internal.misc.Unsafe;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Shared field snapshot/address/RSS helpers for Stage 3. */
public final class Stage3Util {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long OFF_X = offset("x");
    private static final long OFF_Y = offset("y");
    private static final long OFF_TOKEN = offset("token");
    private static final long OFF_B = offset("b");
    private static final long OFF_S = offset("s");
    private static final long OFF_F = offset("f");
    private static final long OFF_D = offset("d");
    private static final long OFF_FLAG = offset("flag");
    private static final long OFF_TAG = offset("tag");

    private Stage3Util() {
    }

    private static long offset(String name) {
        try {
            Field f = Stage3Target.class.getDeclaredField(name);
            return U.objectFieldOffset(f);
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public record Fields(int x, long y, Object token, byte b, short s, float f, double d,
                         boolean flag, int tag) {
        public String describe() {
            return "x=" + x + ",y=" + y + ",b=" + b + ",s=" + s + ",f=" + f + ",d=" + d
                    + ",flag=" + flag + ",tag=" + tag + ",tokenHash=" + System.identityHashCode(token);
        }
    }

    public static Fields setInitial(Object obj, int seed) {
        Object token = new Object();
        int x = seed;
        long y = (long) seed * 1_000_003L + 17L;
        byte b = (byte) (seed * 7 + 3);
        short s = (short) (seed * 13 + 5);
        float f = seed * 0.25f + 1.5f;
        double d = seed * 1.5d + 2.25d;
        boolean flag = (seed & 1) == 0;
        int tag = seed ^ 0x5a5a5a5a;
        U.putInt(obj, OFF_X, x);
        U.putLong(obj, OFF_Y, y);
        U.putReference(obj, OFF_TOKEN, token);
        U.putByte(obj, OFF_B, b);
        U.putShort(obj, OFF_S, s);
        U.putFloat(obj, OFF_F, f);
        U.putDouble(obj, OFF_D, d);
        U.putBoolean(obj, OFF_FLAG, flag);
        U.putInt(obj, OFF_TAG, tag);
        return new Fields(x, y, token, b, s, f, d, flag, tag);
    }

    public static Fields read(Object obj) {
        return new Fields(
                U.getInt(obj, OFF_X),
                U.getLong(obj, OFF_Y),
                U.getReference(obj, OFF_TOKEN),
                U.getByte(obj, OFF_B),
                U.getShort(obj, OFF_S),
                U.getFloat(obj, OFF_F),
                U.getDouble(obj, OFF_D),
                U.getBoolean(obj, OFF_FLAG),
                U.getInt(obj, OFF_TAG));
    }

    public static boolean fieldsEqual(Fields a, Fields b) {
        return a.x == b.x && a.y == b.y && a.token == b.token && a.b == b.b && a.s == b.s
                && Float.floatToIntBits(a.f) == Float.floatToIntBits(b.f)
                && Double.doubleToLongBits(a.d) == Double.doubleToLongBits(b.d)
                && a.flag == b.flag && a.tag == b.tag;
    }

    public static int size(Instrumentation inst, Object obj) {
        return (int) inst.getObjectSize(obj);
    }

    public static long gcCount() {
        long total = 0;
        for (var bean : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = bean.getCollectionCount();
            if (c > 0) total += c;
        }
        return total;
    }

    public static long minorGcCount() {
        long total = 0;
        for (var bean : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            String n = bean.getName().toLowerCase();
            if (n.contains("young") || n.contains("minor") || n.contains("scavenge") || n.contains("copy")) {
                long c = bean.getCollectionCount();
                if (c > 0) total += c;
            }
        }
        return total;
    }

    public static long majorGcCount() {
        long total = 0;
        for (var bean : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            String n = bean.getName().toLowerCase();
            if (n.contains("major") || n.contains("old") || n.contains("mark")) {
                long c = bean.getCollectionCount();
                if (c > 0) total += c;
            }
        }
        return total;
    }

    public static long rssKb() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
                if (line.startsWith("VmRSS:")) {
                    String digits = line.replaceAll("[^0-9]", "");
                    return digits.isEmpty() ? -1 : Long.parseLong(digits);
                }
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return -1;
    }

    public static int countShadowClasses(Instrumentation inst, String prefix) {
        int count = 0;
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c.getName().startsWith(prefix)) {
                count++;
            }
        }
        return count;
    }

    public static List<Class<?>> shadowClasses(Instrumentation inst, String prefix) {
        List<Class<?>> out = new java.util.ArrayList<>();
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c.getName().startsWith(prefix)) {
                out.add(c);
            }
        }
        return out;
    }
}
