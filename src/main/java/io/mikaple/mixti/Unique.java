package io.mikaple.mixti;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a mixin member as private to the mixin. Non-static fields declared by
 * a mixin are stored per target instance in side storage, so they also work
 * for already-loaded targets without changing the target class schema.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD})
public @interface Unique {
}
