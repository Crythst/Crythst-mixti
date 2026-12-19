package io.mikaple.mixti;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Replaces a method invocation inside the target method with a call to the
 * handler.
 *
 * <p>For a non-static invocation the handler parameters are
 * {@code (receiver, args...)}; for a static invocation they are
 * {@code (args...)}. An instance handler additionally receives the target
 * object as {@code this}, exactly like {@link Inject}.</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Redirect {
    /** Target method selector(s), see {@link Inject#method()}. */
    String[] method();

    /** Invocation to redirect. */
    At at();
}
