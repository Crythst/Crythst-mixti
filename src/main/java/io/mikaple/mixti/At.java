package io.mikaple.mixti;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Selects an injection point inside a target method.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({})
public @interface At {
    /** Injection point: {@code HEAD}, {@code RETURN}, {@code TAIL} or {@code INVOKE}. */
    String value();

    /**
     * For {@code INVOKE}: the invoked member in JVM format,
     * for example {@code Lpkg/Owner;name(I)V}.
     */
    String target() default "";

    /** For {@code INVOKE}: {@code BEFORE} (default) or {@code AFTER}. */
    String shift() default "BEFORE";

    /**
     * For {@code INVOKE}: zero-based ordinal of the matching invocation.
     * A negative value matches every occurrence.
     */
    int ordinal() default -1;
}
