package io.mikaple.mixti.shadow;

import io.mikaple.mixti.internal.ShadowSupport;

/**
 * Side-table storage mode. It deliberately delegates to the existing
 * {@link ShadowSupport#getSide} / {@link ShadowSupport#setSide} implementation.
 */
public final class SideTableMode implements StorageMode {
    public static final SideTableMode INSTANCE = new SideTableMode();

    private SideTableMode() {
    }

    @Override
    public String name() {
        return "side-table";
    }

    @Override
    public Object get(Object target, String mixin, String field) {
        return ShadowSupport.getSide(target, mixin, field);
    }

    @Override
    public void set(Object target, String mixin, String field, Object value) {
        ShadowSupport.setSide(target, mixin, field, value);
    }
}
