package io.mikaple.mixti;

/** Thrown when a mixin cannot be parsed, generated or applied. */
public class MixtiException extends RuntimeException {
    public MixtiException(String message) {
        super(message);
    }

    public MixtiException(String message, Throwable cause) {
        super(message, cause);
    }
}
