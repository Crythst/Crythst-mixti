package io.mikaple.mixti.shadow;

/** StorageMode adapter over the striped/lock-free {@link FastSideTable}. */
public final class FastSideTableMode implements StorageMode {
    public static final FastSideTableMode INSTANCE = new FastSideTableMode();

    private FastSideTableMode() {
    }

    /** Static alias for generated helper bytecode; delegates to the same FastSideTable implementation. */
    public static Object getSide(Object target, String mixin, String field) {
        return FastSideTable.getSide(target, mixin, field);
    }

    /** Static alias for generated helper bytecode; delegates to the same FastSideTable implementation. */
    public static void setSide(Object target, String mixin, String field, Object value) {
        FastSideTable.setSide(target, mixin, field, value);
    }

    @Override
    public String name() {
        return "fast-side-table";
    }

    @Override
    public Object get(Object target, String mixin, String field) {
        return FastSideTable.getSide(target, mixin, field);
    }

    @Override
    public void set(Object target, String mixin, String field, Object value) {
        FastSideTable.setSide(target, mixin, field, value);
    }
}
