package io.mikaple.mixti.callback;

/**
 * Cancellation handle passed to injector methods.
 */
public class CallbackInfo {
    private final boolean cancellable;
    private boolean cancelled;

    public CallbackInfo(boolean cancellable) {
        this.cancellable = cancellable;
    }

    /** Cancels the target method, if this callback was declared cancellable. */
    public void cancel() {
        if (!cancellable) {
            throw new IllegalStateException("CallbackInfo is not cancellable");
        }
        this.cancelled = true;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public boolean isCancellable() {
        return cancellable;
    }
}
