package io.mikaple.mixti;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares a mixin class. This is Mixti's replacement for SpongePowered Mixin's
 * {@code @Mixin}.
 *
 * <p>Targets may be declared either as class literals ({@link #value()}) or as
 * class names ({@link #targets()}). Both binary names ({@code a.b.C}) and
 * internal names ({@code a/b/C}) are accepted in {@link #targets()}. Target
 * classes are never loaded in order to read this annotation.</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Mixti {
    /** Target classes as class literals. */
    Class<?>[] value() default {};

    /** Target classes as names (binary or internal). */
    String[] targets() default {};

    /**
     * Mixin priority. Lower priorities are applied first (Sponge Mixin ordering).
     * The default matches SpongePowered Mixin.
     */
    int priority() default 1000;
}
