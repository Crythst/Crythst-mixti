package io.mikaple.mixti.callback;

/**
 * Cancellation and return-value handle for injectors targeting non-void
 * methods.
 *
 * @param <R> the target method return type (boxed for primitives)
 */
public class CallbackInfoReturnable<R> extends CallbackInfo {
    private R returnValue;
    private boolean returnValueSet;

    public CallbackInfoReturnable(R returnValue, boolean cancellable) {
        super(cancellable);
        this.returnValue = returnValue;
    }

    public R getReturnValue() {
        return returnValue;
    }

    /**
     * Replaces the return value. At {@code HEAD} this only takes effect when
     * the callback is also cancelled; at {@code RETURN}/{@code TAIL} it takes
     * effect immediately.
     */
    public void setReturnValue(R value) {
        this.returnValue = value;
        this.returnValueSet = true;
    }

    public boolean isReturnValueSet() {
        return returnValueSet;
    }
}
