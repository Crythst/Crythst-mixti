package io.mikaple.mixti;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Replaces the body of a target method with the annotated handler.
 *
 * <p>When {@link #method()} is empty, the handler method name and descriptor
 * identify the target method (SpongePowered Mixin style).</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Overwrite {
    /** Optional target method selector(s), see {@link Inject#method()}. */
    String[] method() default {};
}
