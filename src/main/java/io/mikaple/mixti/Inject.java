package io.mikaple.mixti;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Injects a mixin handler into one or more target methods.
 *
 * <p>The handler may take a prefix of the target method's parameters, optionally
 * followed by a {@link io.mikaple.mixti.callback.CallbackInfo} (void target
 * methods) or {@link io.mikaple.mixti.callback.CallbackInfoReturnable}
 * (non-void target methods).</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Inject {
    /**
     * Target method selector(s): {@code "name(descriptor)return"} for an exact
     * match, or {@code "name"} when the method name is not overloaded.
     */
    String[] method();

    /** Where to inject. */
    At at();

    /**
     * Whether the handler may cancel the target method via
     * {@link io.mikaple.mixti.callback.CallbackInfo#cancel()}.
     */
    boolean cancellable() default false;
}
