package io.mikaple.mixti.callback;

/**
 * Cancellation and return-value handle for injectors targeting non-void
 * methods.
 *
 * @param <R> the target method return type (boxed for primitives)
 */
public class CallbackInfoReturnable<R>
        extends org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<R> {
    private R returnValue;
    private boolean returnValueSet;

    public CallbackInfoReturnable(R returnValue, boolean cancellable) {
        super("mixti", cancellable, returnValue);
        this.returnValue = returnValue;
    }

    @Override
    public R getReturnValue() {
        return returnValue;
    }

    /**
     * Replaces the return value. At {@code HEAD} this only takes effect when
     * the callback is also cancelled; at {@code RETURN}/{@code TAIL} it takes
     * effect immediately.
     */
    @Override
    public void setReturnValue(R value) {
        CallbackInfo.setCancelled(this);
        this.returnValue = value;
        this.returnValueSet = true;
    }

    public boolean isReturnValueSet() {
        return returnValueSet;
    }

    @Override
    public boolean getReturnValueZ() {
        return returnValue != null && (Boolean) returnValue;
    }

    @Override
    public byte getReturnValueB() {
        return returnValue == null ? 0 : (Byte) returnValue;
    }

    @Override
    public char getReturnValueC() {
        return returnValue == null ? 0 : (Character) returnValue;
    }

    @Override
    public short getReturnValueS() {
        return returnValue == null ? 0 : (Short) returnValue;
    }

    @Override
    public int getReturnValueI() {
        return returnValue == null ? 0 : (Integer) returnValue;
    }

    @Override
    public long getReturnValueJ() {
        return returnValue == null ? 0L : (Long) returnValue;
    }

    @Override
    public float getReturnValueF() {
        return returnValue == null ? 0F : (Float) returnValue;
    }

    @Override
    public double getReturnValueD() {
        return returnValue == null ? 0D : (Double) returnValue;
    }
}
