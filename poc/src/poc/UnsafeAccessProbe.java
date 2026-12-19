package poc;

import sun.misc.Unsafe;

import java.lang.reflect.Field;

/** Probes the default sun.misc.Unsafe memory-access behavior (warn/deny) on the current JDK. */
public final class UnsafeAccessProbe {
    private UnsafeAccessProbe() {
    }

    static class Holder {
        int value;
        long wide;
    }

    public static void main(String[] args) throws Exception {
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Unsafe u = (Unsafe) f.get(null);
        Holder h = new Holder();
        long valueOffset = u.objectFieldOffset(Holder.class.getDeclaredField("value"));
        long wideOffset = u.objectFieldOffset(Holder.class.getDeclaredField("wide"));
        u.putInt(h, valueOffset, 0x1234);
        u.putLong(h, wideOffset, 0x1122334455667788L);
        int v = u.getInt(h, valueOffset);
        long w = u.getLong(h, wideOffset);
        System.out.println("SUN_MISC_UNSAFE_OK valueOffset=" + valueOffset
                + " wideOffset=" + wideOffset + " value=" + Integer.toHexString(v)
                + " wide=" + Long.toHexString(w));
    }
}
