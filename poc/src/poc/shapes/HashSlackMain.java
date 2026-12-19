package poc.shapes;

import io.mikaple.mixti.shadow.FieldLayoutProbe;
import io.mikaple.mixti.shadow.IdMode;
import jdk.internal.misc.Unsafe;
import poc.KlassSwap;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Compact-header hash vs slack supplement: force observable object movement
 * (raw reference-slot value via Unsafe) in forward and reverse order and log
 * object size, raw slack bytes, identityHashCode, $id and raw reference addresses.
 */
public final class HashSlackMain {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final String MIXIN = "hashslack";
    private static final String FIELD = "value";
    private static volatile Object garbageSink;

    private record Shape(String name, String targetName, String shadowName) {
        String shadowSimple() {
            return shadowName.substring(shadowName.lastIndexOf('.') + 1);
        }
    }

    private record FieldSnap(String name, boolean reference, Object value) {
    }

    private static final List<Shape> SHAPES = List.of(
            new Shape("all-int", "poc.shapes.AllIntShape", "poc.shapes.AllIntShapeIdShadow"),
            new Shape("with-long", "poc.shapes.WithLongShape", "poc.shapes.WithLongShapeIdShadow"),
            new Shape("with-byte", "poc.shapes.WithByteShape", "poc.shapes.WithByteShapeIdShadow"),
            new Shape("multi-level", "poc.shapes.MultiLevelShape", "poc.shapes.MultiLevelShapeIdShadow"),
            new Shape("mc-like-24", "poc.shapes.McLikeA2", "poc.shapes.McLikeAIdShadow"),
            new Shape("mc-like-40", "poc.shapes.McLikeB3", "poc.shapes.McLikeBIdShadow"),
            new Shape("mc-like-56", "poc.shapes.McLikeC3", "poc.shapes.McLikeCIdShadow")
    );

    private record MoveEvidence(long rawBefore, long rawAfter, long keyBefore, long keyAfter,
                                long gcBefore, long gcAfter, long youngBefore, long youngAfter,
                                int batches) {
    }

    private HashSlackMain() {
    }

    public static void main(String[] args) throws Exception {
        Instrumentation inst = (Instrumentation) System.getProperties().get("poc.instrumentation");
        check(inst != null, "missing -javaagent Instrumentation");
        System.out.println("HASHSLACK_START jdk=" + System.getProperty("java.version")
                + " args=" + String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments())
                + " refScale=" + U.arrayIndexScale(Object[].class)
                + " arrayBase=" + U.arrayBaseOffset(Object[].class));
        KlassSwap swap = KlassSwap.create();
        boolean any = false;
        boolean unsafe = false;
        for (Shape shape : SHAPES) {
            Class<?> target = Class.forName(shape.targetName);
            byte[] bytes = readResource("/poc/shapes/" + shape.shadowSimple() + ".class");
            Class<?> shadow = MethodHandles.privateLookupIn(target, MethodHandles.lookup()).defineClass(bytes);
            FieldLayoutProbe.HandleLayout layout = FieldLayoutProbe.probeIntHandle(target, shadow, inst);
            if (!layout.usable()) {
                continue;
            }
            any = true;
            System.out.println("HASHSLACK_LAYOUT shape=" + shape.name + " target=" + target.getName()
                    + " shadow=" + shadow.getName()
                    + " targetSize=" + layout.targetSize() + " shadowSize=" + layout.shadowSize()
                    + " maxFieldEnd=" + layout.maxFieldEnd() + " tailSlack=" + layout.tailSlack()
                    + " handleOffset=" + layout.handleOffset() + " handleSize=" + layout.handleSize()
                    + " compact=" + layout.compactHeader());
            IdMode idMode = new IdMode(shadow, layout.handleOffset());
            boolean f = runForward(shape, target, shadow, layout, idMode, swap, inst);
            boolean r = runReverse(shape, target, shadow, layout, idMode, swap, inst);
            unsafe |= f | r;
        }
        System.out.println("HASHSLACK_DONE anyShape=" + any + " unsafe=" + unsafe);
        if (!any) throw new IllegalStateException("no shape with usable 4-byte slack");
    }

    private static boolean runForward(Shape shape, Class<?> target, Class<?> shadow,
                                      FieldLayoutProbe.HandleLayout layout, IdMode idMode,
                                      KlassSwap swap, Instrumentation inst) throws Exception {
        String tag = "shape=" + shape.name + " order=forward";
        Object[] holder = new Object[1];
        Object obj = target.getConstructor().newInstance();
        List<FieldSnap> fields = setAndSnapshot(obj);
        holder[0] = obj;
        long raw0 = rawRef(holder);
        int size0 = size(inst, obj);
        String slack0 = hexSlack(obj, layout);
        String handle0 = hexBytes(obj, layout.handleOffset(), layout.handleSize());
        int id0 = U.getInt(obj, layout.handleOffset());
        System.out.println("HASHSLACK " + tag + " step=created size=" + size0
                + " rawRef=0x" + Long.toHexString(raw0) + " addrKey=0x" + Long.toHexString(addrKey(raw0))
                + " slack=" + slack0 + " handleRegion=" + handle0 + " hash=unset id=" + id0);

        int hash = System.identityHashCode(obj);
        System.out.println("HASHSLACK " + tag + " step=hash_taken size=" + size(inst, obj)
                + " rawRef=0x" + Long.toHexString(rawRef(holder))
                + " addrKey=0x" + Long.toHexString(addrKey(rawRef(holder)))
                + " slack=" + hexSlack(obj, layout) + " handleRegion=" + hexBytes(obj, layout.handleOffset(), layout.handleSize())
                + " hash=" + hash + " id=" + id0);

        MoveEvidence move1 = forceMove(holder, "forward-after-hash");
        int size1 = size(inst, obj);
        String slack1 = hexSlack(obj, layout);
        String handle1 = hexBytes(obj, layout.handleOffset(), layout.handleSize());
        int id1 = U.getInt(obj, layout.handleOffset());
        boolean grew1 = size1 != size0;
        boolean nonzeroSlack1 = !allZero(slack1);
        System.out.println("HASHSLACK " + tag + " step=moved_after_hash size=" + size1
                + " sizeUnchanged=" + !grew1
                + " rawRefBefore=0x" + Long.toHexString(move1.rawBefore())
                + " rawRefAfter=0x" + Long.toHexString(move1.rawAfter())
                + " addrKeyBefore=0x" + Long.toHexString(move1.keyBefore())
                + " addrKeyAfter=0x" + Long.toHexString(move1.keyAfter())
                + " gc=" + move1.gcBefore() + "->" + move1.gcAfter()
                + " youngGc=" + move1.youngBefore() + "->" + move1.youngAfter()
                + " allocBatches=" + move1.batches()
                + " slack=" + slack1 + " handleRegion=" + handle1
                + " hash=" + System.identityHashCode(obj) + " id=" + id1
                + " moved=" + (move1.keyBefore() != move1.keyAfter())
                + " slackNonZero=" + nonzeroSlack1);
        if (grew1 || nonzeroSlack1) {
            System.out.println("HASHSLACK_FLAG " + tag + " order=forward reason="
                    + (grew1 ? "getObjectSize grew " + size0 + "->" + size1 : "")
                    + (grew1 && nonzeroSlack1 ? "," : "")
                    + (nonzeroSlack1 ? "slack non-zero after hash+move: " + slack1 : ""));
            return true;
        }
        assertFieldsEqual(obj, fields, "forward-moved-after-hash");
        if (System.identityHashCode(obj) != hash) severe("forward hash changed after move");
        if (id1 != 0) severe("forward $id became non-zero before swap: " + id1);

        // d) swap moved object to IdShadow, write $id, GC/move again, verify.
        check(swap.swap(holder[0], shadow), "forward swap failed");
        int size2 = size(inst, obj);
        int idAfterSwap = U.getInt(obj, layout.handleOffset());
        System.out.println("HASHSLACK " + tag + " step=swapped size=" + size2
                + " rawRef=0x" + Long.toHexString(rawRef(holder))
                + " slack=" + hexSlack(obj, layout)
                + " handleRegion=" + hexBytes(obj, layout.handleOffset(), layout.handleSize())
                + " hash=" + System.identityHashCode(obj) + " id=" + idAfterSwap);
        if (size2 != size0) severe("forward swap changed size " + size0 + "->" + size2);
        if (idAfterSwap != 0) severe("forward $id non-zero after swap: " + idAfterSwap);
        if (System.identityHashCode(obj) != hash) severe("forward swap changed hash");

        Object payload = new Object();
        WeakReference<Object> weakPayload = new WeakReference<>(payload);
        idMode.set(holder[0], MIXIN, FIELD, payload);
        int rawId = U.getInt(obj, layout.handleOffset());
        System.out.println("HASHSLACK " + tag + " step=id_written size=" + size(inst, obj)
                + " rawRef=0x" + Long.toHexString(rawRef(holder))
                + " slack=" + hexSlack(obj, layout)
                + " handleRegion=" + hexBytes(obj, layout.handleOffset(), layout.handleSize())
                + " hash=" + System.identityHashCode(obj) + " id=" + rawId
                + " getValue=" + (idMode.get(obj, MIXIN, FIELD) == payload));
        if (rawId == 0) severe("forward IdMode assigned zero id");
        if (System.identityHashCode(obj) != hash) severe("forward IdMode.set changed hash");
        payload = null;

        MoveEvidence move2 = forceMove(holder, "forward-after-id");
        int size3 = size(inst, obj);
        int hashAfter = System.identityHashCode(obj);
        int idAfterMove = U.getInt(obj, layout.handleOffset());
        Object got = idMode.get(obj, MIXIN, FIELD);
        System.out.println("HASHSLACK " + tag + " step=moved_after_id size=" + size3
                + " rawRefBefore=0x" + Long.toHexString(move2.rawBefore())
                + " rawRefAfter=0x" + Long.toHexString(move2.rawAfter())
                + " addrKeyBefore=0x" + Long.toHexString(move2.keyBefore())
                + " addrKeyAfter=0x" + Long.toHexString(move2.keyAfter())
                + " gc=" + move2.gcBefore() + "->" + move2.gcAfter()
                + " youngGc=" + move2.youngBefore() + "->" + move2.youngAfter()
                + " allocBatches=" + move2.batches()
                + " moved=" + (move2.keyBefore() != move2.keyAfter())
                + " slack=" + hexSlack(obj, layout)
                + " handleRegion=" + hexBytes(obj, layout.handleOffset(), layout.handleSize())
                + " hash=" + hashAfter + " id=" + idAfterMove
                + " weakPayloadAlive=" + (weakPayload.get() != null)
                + " valueIdentity=" + (got == weakPayload.get()));
        if (size3 != size0) severe("forward post-id move changed size " + size0 + "->" + size3);
        if (hashAfter != hash) severe("forward hash changed after post-id move: " + hash + "->" + hashAfter);
        if (idAfterMove != rawId) severe("forward $id changed after post-id move: " + rawId + "->" + idAfterMove);
        if (weakPayload.get() == null || got != weakPayload.get()) severe("forward IdMode payload lost");
        assertFieldsEqual(obj, fields, "forward-final");
        System.out.println("HASHSLACK_PASS " + tag);
        return false;
    }

    private static boolean runReverse(Shape shape, Class<?> target, Class<?> shadow,
                                      FieldLayoutProbe.HandleLayout layout, IdMode idMode,
                                      KlassSwap swap, Instrumentation inst) throws Exception {
        String tag = "shape=" + shape.name + " order=reverse";
        Object[] holder = new Object[1];
        Object obj = target.getConstructor().newInstance();
        List<FieldSnap> fields = setAndSnapshot(obj);
        holder[0] = obj;
        long raw0 = rawRef(holder);
        int size0 = size(inst, obj);
        int id0 = U.getInt(obj, layout.handleOffset());
        System.out.println("HASHSLACK " + tag + " step=created size=" + size0
                + " rawRef=0x" + Long.toHexString(raw0) + " addrKey=0x" + Long.toHexString(addrKey(raw0))
                + " slack=" + hexSlack(obj, layout)
                + " handleRegion=" + hexBytes(obj, layout.handleOffset(), layout.handleSize())
                + " hash=unset id=" + id0);
        if (id0 != 0) severe("reverse $id region not zero before swap: " + id0);

        check(swap.swap(holder[0], shadow), "reverse swap failed");
        int idAfterSwap = U.getInt(obj, layout.handleOffset());
        System.out.println("HASHSLACK " + tag + " step=swapped size=" + size(inst, obj)
                + " rawRef=0x" + Long.toHexString(rawRef(holder))
                + " slack=" + hexSlack(obj, layout)
                + " handleRegion=" + hexBytes(obj, layout.handleOffset(), layout.handleSize())
                + " hash=unset id=" + idAfterSwap);
        if (idAfterSwap != 0) severe("reverse $id non-zero after swap: " + idAfterSwap);

        Object payload = new Object();
        WeakReference<Object> weakPayload = new WeakReference<>(payload);
        idMode.set(holder[0], MIXIN, FIELD, payload);
        int rawId = U.getInt(obj, layout.handleOffset());
        System.out.println("HASHSLACK " + tag + " step=id_written size=" + size(inst, obj)
                + " rawRef=0x" + Long.toHexString(rawRef(holder))
                + " slack=" + hexSlack(obj, layout)
                + " handleRegion=" + hexBytes(obj, layout.handleOffset(), layout.handleSize())
                + " hash=unset id=" + rawId
                + " getValue=" + (idMode.get(obj, MIXIN, FIELD) == payload));
        if (rawId == 0) severe("reverse IdMode assigned zero id");
        payload = null;

        String slackAfterId = hexSlack(obj, layout);
        int hash = System.identityHashCode(obj);
        int idAfterHash = U.getInt(obj, layout.handleOffset());
        String slackAfterHash = hexSlack(obj, layout);
        int sizeAfterHash = size(inst, obj);
        boolean slackChangedByHash = !slackAfterHash.equals(slackAfterId);
        boolean idChangedByHash = idAfterHash != rawId;
        System.out.println("HASHSLACK " + tag + " step=hash_taken_after_id size=" + sizeAfterHash
                + " sizeUnchanged=" + (sizeAfterHash == size0)
                + " rawRef=0x" + Long.toHexString(rawRef(holder))
                + " slackBeforeHash=" + slackAfterId
                + " slack=" + slackAfterHash
                + " handleRegion=" + hexBytes(obj, layout.handleOffset(), layout.handleSize())
                + " hash=" + hash + " id=" + idAfterHash
                + " slackChangedByHash=" + slackChangedByHash
                + " idChangedByHash=" + idChangedByHash);
        if (slackChangedByHash || idChangedByHash || sizeAfterHash != size0) {
            System.out.println("HASHSLACK_FLAG " + tag + " order=reverse reason="
                    + (slackChangedByHash ? "slack changed by hash " + slackAfterId + "->" + slackAfterHash + " " : "")
                    + (idChangedByHash ? "id changed by hash " + rawId + "->" + idAfterHash + " " : "")
                    + (sizeAfterHash != size0 ? "size changed " + size0 + "->" + sizeAfterHash : ""));
            return true;
        }

        MoveEvidence move = forceMove(holder, "reverse-after-hash");
        int sizeEnd = size(inst, obj);
        int hashEnd = System.identityHashCode(obj);
        int idEnd = U.getInt(obj, layout.handleOffset());
        Object got = idMode.get(obj, MIXIN, FIELD);
        System.out.println("HASHSLACK " + tag + " step=moved_after_hash size=" + sizeEnd
                + " rawRefBefore=0x" + Long.toHexString(move.rawBefore())
                + " rawRefAfter=0x" + Long.toHexString(move.rawAfter())
                + " addrKeyBefore=0x" + Long.toHexString(move.keyBefore())
                + " addrKeyAfter=0x" + Long.toHexString(move.keyAfter())
                + " gc=" + move.gcBefore() + "->" + move.gcAfter()
                + " youngGc=" + move.youngBefore() + "->" + move.youngAfter()
                + " allocBatches=" + move.batches()
                + " moved=" + (move.keyBefore() != move.keyAfter())
                + " slack=" + hexSlack(obj, layout)
                + " handleRegion=" + hexBytes(obj, layout.handleOffset(), layout.handleSize())
                + " hash=" + hashEnd + " id=" + idEnd
                + " weakPayloadAlive=" + (weakPayload.get() != null)
                + " valueIdentity=" + (got == weakPayload.get()));
        if (sizeEnd != size0) severe("reverse post-move size changed " + size0 + "->" + sizeEnd);
        if (hashEnd != hash) severe("reverse hash changed after move: " + hash + "->" + hashEnd);
        if (idEnd != rawId) severe("reverse $id changed after move: " + rawId + "->" + idEnd);
        if (weakPayload.get() == null || got != weakPayload.get()) severe("reverse IdMode payload lost");
        assertFieldsEqual(obj, fields, "reverse-final");
        System.out.println("HASHSLACK_PASS " + tag);
        return false;
    }

    private static MoveEvidence forceMove(Object[] holder, String label) throws Exception {
        long rawBefore = rawRef(holder);
        long keyBefore = addrKey(rawBefore);
        long gcBefore = gcCount();
        long youngBefore = youngGcCount();
        long deadline = System.currentTimeMillis() + 10_000;
        int batches = 0;
        while (System.currentTimeMillis() < deadline) {
            // Allocation-driven collection only: System.gc() would promote the target to
            // G1 old generation after the first move, making a second young relocation hard
            // to observe. Small batches + immediate raw-slot polling stop at the first move.
            for (int i = 0; i < 32; i++) {
                byte[] junk = new byte[32 * 1024];
                junk[(int) (i & (junk.length - 1))] = (byte) (batches + i);
                garbageSink = junk;
            }
            batches++;
            long rawNow = rawRef(holder);
            long keyNow = addrKey(rawNow);
            if (keyNow != keyBefore) {
                return new MoveEvidence(rawBefore, rawNow, keyBefore, keyNow,
                        gcBefore, gcCount(), youngBefore, youngGcCount(), batches);
            }
        }
        severe("could not observe object move for " + label
                + " rawRef=0x" + Long.toHexString(rawBefore)
                + " addrKey=0x" + Long.toHexString(keyBefore));
        return null;
    }

    private static long youngGcCount() {
        long total = 0;
        for (var bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            String n = bean.getName().toLowerCase();
            if (n.contains("young") || n.contains("minor") || n.contains("scavenge") || n.contains("copy")) {
                long c = bean.getCollectionCount();
                if (c > 0) total += c;
            }
        }
        return total;
    }

    private static long rawRef(Object[] holder) {
        long base = U.arrayBaseOffset(Object[].class);
        int scale = U.arrayIndexScale(Object[].class);
        if (scale == 4) {
            return ((long) U.getInt(holder, base)) & 0xffffffffL;
        }
        return U.getLong(holder, base);
    }

    private static long addrKey(long raw) {
        int scale = U.arrayIndexScale(Object[].class);
        if (scale == 4) {
            return raw & 0xffffffffL;
        }
        // ZGC 64-bit colored pointer: low 32 bits hold heap/page offset for these -Xmx256m runs.
        return raw & 0xffffffffL;
    }

    private static int size(Instrumentation inst, Object obj) {
        return (int) inst.getObjectSize(obj);
    }

    private static String hexSlack(Object obj, FieldLayoutProbe.HandleLayout layout) {
        int from = layout.maxFieldEnd();
        int len = (int) layout.targetSize() - from;
        return hexBytes(obj, from, Math.max(0, len));
    }

    private static String hexBytes(Object obj, int from, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) {
            int b = U.getByte(obj, from + i) & 0xff;
            if (b < 16) sb.append('0');
            sb.append(Integer.toHexString(b));
        }
        return sb.toString();
    }

    private static boolean allZero(String hex) {
        for (int i = 0; i < hex.length(); i++) {
            if (hex.charAt(i) != '0') return false;
        }
        return true;
    }

    private static void severe(String message) {
        String text = "SEVERE_DEFECT hash-slack: " + message;
        System.out.println(text);
        System.out.flush();
        throw new AssertionError(text);
    }

    private static void check(boolean cond, String msg) {
        if (!cond) severe(msg);
    }

    private static List<FieldSnap> setAndSnapshot(Object target) {
        List<FieldSnap> snaps = new ArrayList<>();
        int i = 0;
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getName().equals("$id")) continue;
                long off = U.objectFieldOffset(f);
                Class<?> t = f.getType();
                Object value;
                boolean ref = !t.isPrimitive();
                if (t == int.class) { value = 1000 + i; U.putInt(target, off, (Integer) value); }
                else if (t == long.class) { value = 2000L + i; U.putLong(target, off, (Long) value); }
                else if (t == byte.class) { value = (byte) (10 + i); U.putByte(target, off, (Byte) value); }
                else if (t == short.class) { value = (short) (20 + i); U.putShort(target, off, (Short) value); }
                else if (t == boolean.class) { value = (i & 1) == 0; U.putBoolean(target, off, (Boolean) value); }
                else if (t == float.class) { value = 1.5f + i; U.putFloat(target, off, (Float) value); }
                else if (t == double.class) { value = 2.5d + i; U.putDouble(target, off, (Double) value); }
                else if (t == char.class) { value = (char) ('a' + i); U.putChar(target, off, (Character) value); }
                else { value = new Object(); U.putReference(target, off, value); }
                snaps.add(new FieldSnap(f.getName(), ref, value));
                i++;
            }
        }
        return snaps;
    }

    private static void assertFieldsEqual(Object obj, List<FieldSnap> before, String label) {
        Map<String, FieldSnap> byName = new LinkedHashMap<>();
        for (FieldSnap s : before) byName.put(s.name, s);
        int seen = 0;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getName().equals("$id")) continue;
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
                    if (a != e.value) severe(label + " reference field " + f.getName() + " changed");
                } else if (!e.value.equals(a)) {
                    severe(label + " primitive field " + f.getName() + " changed " + e.value + "->" + a);
                }
            }
        }
        if (seen != byName.size()) severe(label + " field count changed");
    }

    private static byte[] readResource(String name) throws Exception {
        try (InputStream in = HashSlackMain.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("missing resource " + name);
            return in.readAllBytes();
        }
    }

    private static long gcCount() {
        long total = 0;
        for (var bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = bean.getCollectionCount();
            if (c > 0) total += c;
        }
        return total;
    }
}
