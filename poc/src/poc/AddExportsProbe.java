package poc;

import jdk.internal.misc.Unsafe;

/** Probes jdk.internal.misc access at runtime without startup --add-exports (exported by AddExportsAgent). */
public final class AddExportsProbe {
    private AddExportsProbe() {
    }

    public static class Box {
        int value;
    }

    public static void main(String[] args) throws Exception {
        Unsafe u = Unsafe.getUnsafe();
        long offset = u.objectFieldOffset(Box.class.getDeclaredField("value"));
        Box b = new Box();
        u.putInt(b, offset, 0x12345678);
        int read = u.getInt(b, offset);
        System.out.println("ADDEXPORTS_PROBE_OK value=0x" + Integer.toHexString(read)
                + " offset=" + offset
                + " probeModule=" + AddExportsProbe.class.getModule()
                + " unnamed=" + ClassLoader.getSystemClassLoader().getUnnamedModule());
        if (read != 0x12345678) {
            throw new AssertionError("Unsafe int roundtrip failed");
        }
    }
}
