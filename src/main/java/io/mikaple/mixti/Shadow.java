package io.mikaple.mixti;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares a field or method that lives on the target class.
 *
 * <p>Shadow fields are read and written through {@code sun.misc.Unsafe}, and
 * shadow method calls are routed through cached reflection/MethodHandles, so
 * private target members work even when the mixin is applied after the target
 * class has already been loaded.</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD})
public @interface Shadow {
}
