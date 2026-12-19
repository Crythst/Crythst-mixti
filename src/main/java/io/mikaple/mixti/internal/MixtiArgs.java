package io.mikaple.mixti.internal;

import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

/** Concrete Sponge Args implementation used by @ModifyArgs. */
public final class MixtiArgs extends Args {
    public MixtiArgs(Object[] values) {
        super(values);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(int index) {
        return (T) values[index];
    }

    @Override
    public <T> void set(int index, T value) {
        values[index] = value;
    }

    @Override
    public void setAll(Object... values) {
        System.arraycopy(values, 0, this.values, 0, Math.min(values.length, this.values.length));
    }
}
