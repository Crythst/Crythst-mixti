package poc.stage3;

import io.mikaple.mixti.shadow.FieldLayoutProbe;
import jdk.internal.misc.Unsafe;
import poc.Extra;
import poc.KlassSwap;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Control: compact headers, tailSlack=0 shapes, hash -> move -> no-field swap -> move. */
public final class ControlTailZeroMain {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static volatile Object garbageSink;

    private record Shape(String name, String target, String shadow) {
    }

    private record FieldSnap(String name, boolean reference, Object value) {
    }

    private static final List<Shape> SHAPES = List.of(
            new Shape("all-int", "poc.shapes.AllIntShape", "poc.shapes.AllIntShapeNoFieldShadow"),
            new Shape("multi-level", "poc.shapes.MultiLevelShape", "poc.shapes.MultiLevelShapeNoFieldShadow"),
            new Shape("mc-like-24", "poc.shapes.McLikeA2", "poc.shapes.McLikeANoFieldShadow")
    );

    private ControlTailZeroMain() {
    }

    public static void main(String[] args) throws Exception {
        Instrumentation inst = (Instrumentation) System.getProperties().get("poc.instrumentation");
        if (inst == null) throw new IllegalStateException("missing Instrumentation");
        System.out.println("CONTROL_START jdk=" + System.getProperty("java.version")
                + " refScale=" + U.arrayIndexScale(Object[].class)
                + " args=" + String.join(" ", java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()));
        KlassSwap swap = KlassSwap.create();
        for (Shape shape : SHAPES) {
            Class<?> target = Class.forName(shape.target);
            byte[] bytes = readResource("/poc/shapes/" + shape.shadow.substring(shape.shadow.lastIndexOf('.') + 1) + ".class");
            Class<?> shadow = MethodHandles.privateLookupIn(target, MethodHandles.lookup()).defineClass(bytes);
            FieldLayoutProbe.HandleLayout layout = FieldLayoutProbe.probeIntHandle(target, shadow, inst);
            if (layout.tailSlack() != 0 || !layout.compactHeader() || layout.targetSize() != layout.shadowSize()
                    || shadow.getDeclaredFields().length != 0) {
                severe("unexpected layout shape=" + shape.name + " " + layout.describe()
                        + " shadowFields=" + shadow.getDeclaredFields().length);
            }
            System.out.println("CONTROL_LAYOUT shape=" + shape.name + " targetSize=" + layout.targetSize()
                    + " shadowSize=" + layout.shadowSize() + " maxFieldEnd=" + layout.maxFieldEnd()
                    + " tailSlack=" + layout.tailSlack() + " compact=" + layout.compactHeader()
                    + " shadowDeclaredFields=" + shadow.getDeclaredFields().length);
            runShape(shape, target, shadow, layout, swap, inst);
        }
        System.out.println("CONTROL_DONE");
    }

    private static void runShape(Shape shape, Class<?> target, Class<?> shadow,
                                 FieldLayoutProbe.HandleLayout layout, KlassSwap swap,
                                 Instrumentation inst) throws Exception {
        Object[] holder = new Object[1];
        Object obj = target.getConstructor().newInstance();
        List<FieldSnap> fields = setAndSnapshot(obj);
        holder[0] = obj;
        int size0 = (int) inst.getObjectSize(obj);
        long raw0 = rawRef(holder);
        System.out.println("CONTROL shape=" + shape.name + " step=created size=" + size0
                + " rawRef=0x" + Long.toHexString(raw0) + " key=0x" + Long.toHexString(addrKey(raw0))
                + " hash=unset fieldsEqual=true fieldCount=" + fields.size());
        int hash = System.identityHashCode(obj);
        System.out.println("CONTROL shape=" + shape.name + " step=hash_taken size=" + (int) inst.getObjectSize(obj)
                + " rawRef=0x" + Long.toHexString(rawRef(holder)) + " hash=" + hash + " fieldsEqual=true");

        Move m1 = forceMove(holder, shape.name + "-before-swap");
        int size1 = (int) inst.getObjectSize(obj);
        int hash1 = System.identityHashCode(obj);
        boolean f1 = checkFields(obj, fields, shape.name + "-moved-before-swap");
        System.out.println("CONTROL shape=" + shape.name + " step=moved_before_swap size=" + size1
                + " sizeUnchanged=" + (size1 == size0)
                + " rawRefBefore=0x" + Long.toHexString(m1.rawBefore) + " rawRefAfter=0x" + Long.toHexString(m1.rawAfter)
                + " keyBefore=0x" + Long.toHexString(m1.keyBefore) + " keyAfter=0x" + Long.toHexString(m1.keyAfter)
                + " gc=" + m1.gcBefore + "->" + m1.gcAfter + " moved=" + (m1.keyBefore != m1.keyAfter)
                + " hash=" + hash1 + " hashUnchanged=" + (hash1 == hash) + " fieldsEqual=" + f1);
        if (size1 != size0 || hash1 != hash || !f1) severe("control pre-swap verification failed " + shape.name);
        if (m1.keyBefore == m1.keyAfter) severe("control object did not move before swap " + shape.name);

        if (!swap.swap(holder[0], shadow)) severe("control swap failed " + shape.name);
        int size2 = (int) inst.getObjectSize(obj);
        int hash2 = System.identityHashCode(obj);
        boolean f2 = checkFields(obj, fields, shape.name + "-swapped");
        String hello2 = (String) target.getMethod("hello").invoke(obj);
        boolean extra = obj instanceof Extra && "extra".equals(((Extra) obj).extra());
        System.out.println("CONTROL shape=" + shape.name + " step=swapped size=" + size2
                + " sizeUnchanged=" + (size2 == size0) + " class=" + obj.getClass().getName()
                + " rawRef=0x" + Long.toHexString(rawRef(holder))
                + " hash=" + hash2 + " hashUnchanged=" + (hash2 == hash)
                + " fieldsEqual=" + f2 + " hello=" + hello2 + " extra=" + extra);
        if (size2 != size0 || hash2 != hash || !f2 || !"patched".equals(hello2) || !extra) {
            severe("control post-swap verification failed " + shape.name);
        }

        Move m2 = forceMove(holder, shape.name + "-after-swap");
        int size3 = (int) inst.getObjectSize(obj);
        int hash3 = System.identityHashCode(obj);
        boolean f3 = checkFields(obj, fields, shape.name + "-moved-after-swap");
        String hello3 = (String) target.getMethod("hello").invoke(obj);
        System.out.println("CONTROL shape=" + shape.name + " step=moved_after_swap size=" + size3
                + " sizeUnchanged=" + (size3 == size0)
                + " rawRefBefore=0x" + Long.toHexString(m2.rawBefore) + " rawRefAfter=0x" + Long.toHexString(m2.rawAfter)
                + " keyBefore=0x" + Long.toHexString(m2.keyBefore) + " keyAfter=0x" + Long.toHexString(m2.keyAfter)
                + " gc=" + m2.gcBefore + "->" + m2.gcAfter + " moved=" + (m2.keyBefore != m2.keyAfter)
                + " hash=" + hash3 + " hashUnchanged=" + (hash3 == hash) + " fieldsEqual=" + f3
                + " class=" + obj.getClass().getName() + " hello=" + hello3);
        if (size3 != size0 || hash3 != hash || !f3 || !"patched".equals(hello3)
                || obj.getClass() != shadow || m2.keyBefore == m2.keyAfter) {
            severe("control post-move verification failed " + shape.name);
        }
        System.out.println("CONTROL_PASS shape=" + shape.name);
    }

    private record Move(long rawBefore, long rawAfter, long keyBefore, long keyAfter,
                        long gcBefore, long gcAfter) {
    }

    private static Move forceMove(Object[] holder, String label) throws Exception {
        long rawBefore = rawRef(holder);
        long keyBefore = addrKey(rawBefore);
        long gcBefore = Stage3Util.gcCount();
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            for (int i = 0; i < 32; i++) {
                byte[] junk = new byte[32 * 1024];
                junk[i & (junk.length - 1)] = (byte) i;
                garbageSink = junk;
            }
            long rawNow = rawRef(holder);
            long keyNow = addrKey(rawNow);
            if (keyNow != keyBefore) {
                return new Move(rawBefore, rawNow, keyBefore, keyNow, gcBefore, Stage3Util.gcCount());
            }
        }
        severe("control could not observe move for " + label
                + " rawRef=0x" + Long.toHexString(rawBefore));
        return null;
    }

    private static long rawRef(Object[] holder) {
        long base = U.arrayBaseOffset(Object[].class);
        int scale = U.arrayIndexScale(Object[].class);
        if (scale == 4) return ((long) U.getInt(holder, base)) & 0xffffffffL;
        return U.getLong(holder, base);
    }

    private static long addrKey(long raw) {
        return raw & 0xffffffffL;
    }

    private static List<FieldSnap> setAndSnapshot(Object target) {
        List<FieldSnap> snaps = new ArrayList<>();
        int i = 0;
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                long off = U.objectFieldOffset(f);
                Class<?> t = f.getType();
                Object value;
                boolean ref = !t.isPrimitive();
                if (t == int.class) { value = 100 + i; U.putInt(target, off, (Integer) value); }
                else if (t == long.class) { value = 200L + i; U.putLong(target, off, (Long) value); }
                else if (t == byte.class) { value = (byte) (10 + i); U.putByte(target, off, (Byte) value); }
                else if (t == short.class) { value = (short) (20 + i); U.putShort(target, off, (Short) value); }
                else if (t == boolean.class) { value = (i & 1) == 0; U.putBoolean(target, off, (Boolean) value); }
                else if (t == float.class) { value = 1.25f + i; U.putFloat(target, off, (Float) value); }
                else if (t == double.class) { value = 2.5d + i; U.putDouble(target, off, (Double) value); }
                else if (t == char.class) { value = (char) ('A' + i); U.putChar(target, off, (Character) value); }
                else if (t.isArray()) {
                    Class<?> comp = t.getComponentType();
                    Object arr = Array.newInstance(comp, 2);
                    Array.set(arr, 0, componentValue(comp, 11 + i));
                    Array.set(arr, 1, componentValue(comp, 22 + i));
                    value = arr;
                    U.putReference(target, off, value);
                } else {
                    value = new Object();
                    U.putReference(target, off, value);
                }
                snaps.add(new FieldSnap(f.getName(), ref, value));
                i++;
            }
        }
        return snaps;
    }

    private static Object componentValue(Class<?> comp, int v) {
        if (comp == int.class) return v;
        if (comp == long.class) return (long) v;
        if (comp == short.class) return (short) v;
        if (comp == byte.class) return (byte) v;
        if (comp == boolean.class) return (v & 1) == 0;
        if (comp == float.class) return (float) v;
        if (comp == double.class) return (double) v;
        if (comp == char.class) return (char) ('A' + (v % 26));
        return new Object();
    }

    private static boolean checkFields(Object obj, List<FieldSnap> before, String label) {
        Map<String, FieldSnap> byName = new LinkedHashMap<>();
        for (FieldSnap s : before) byName.put(s.name, s);
        int seen = 0;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                FieldSnap e = byName.get(f.getName());
                if (e == null) continue;
                seen++;
                long off = U.objectFieldOffset(f);
                Class<?> t = f.getType();
                Object a;
                if (t == int.class) a = U.getInt(obj, off);
                else if (t == long.class) a = U.getLong(obj, off);
                else if (t == byte.class) a = U.getByte(obj, off);
                else if (t == short.class) a = U.getShort(obj, off);
                else if (t == boolean.class) a = U.getBoolean(obj, off);
                else if (t == float.class) a = U.getFloat(obj, off);
                else if (t == double.class) a = U.getDouble(obj, off);
                else if (t == char.class) a = U.getChar(obj, off);
                else a = U.getReference(obj, off);
                if (e.reference) {
                    if (a != e.value) { severe(label + " ref field " + f.getName() + " changed"); return false; }
                } else if (!e.value.equals(a)) {
                    severe(label + " primitive field " + f.getName() + " changed " + e.value + "->" + a);
                    return false;
                }
            }
        }
        if (seen != byName.size()) { severe(label + " field count changed"); return false; }
        return true;
    }

    private static byte[] readResource(String name) throws Exception {
        try (InputStream in = ControlTailZeroMain.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("missing " + name);
            return in.readAllBytes();
        }
    }

    private static void severe(String msg) {
        String text = "SEVERE_DEFECT stage3-control: " + msg;
        System.out.println(text);
        System.out.flush();
        throw new AssertionError(text);
    }
}
