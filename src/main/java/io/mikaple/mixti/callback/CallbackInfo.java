package io.mikaple.mixti.callback;

import java.lang.reflect.Field;

/**
 * Cancellation handle passed to injector methods.
 *
 * <p>Extends Sponge Mixin's {@code CallbackInfo} so a handler callback can be
 * passed to third-party helper methods that were compiled against Sponge's
 * callback type even when the Sponge Mixin engine itself is not installed.</p>
 */
public class CallbackInfo extends org.spongepowered.asm.mixin.injection.callback.CallbackInfo {
    private static final Field CANCELLED_FIELD = findCancelledField();

    public CallbackInfo(boolean cancellable) {
        super("mixti", cancellable);
    }

    /** Marks the callback as cancelled even when it was not declared cancellable. */
    protected void markCancelled() {
        setCancelled(this);
    }

    static void setCancelled(org.spongepowered.asm.mixin.injection.callback.CallbackInfo info) {
        if (CANCELLED_FIELD != null) {
            try {
                CANCELLED_FIELD.setBoolean(info, true);
                return;
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Unable to mark CallbackInfo cancelled", e);
            }
        }
        // Fallback for uncommon Sponge implementations.
        try {
            info.cancel();
        } catch (RuntimeException e) {
            throw new IllegalStateException("CallbackInfo is not cancellable", e);
        }
    }

    private static Field findCancelledField() {
        try {
            Field field = org.spongepowered.asm.mixin.injection.callback.CallbackInfo.class
                    .getDeclaredField("cancelled");
            field.setAccessible(true);
            return field;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
