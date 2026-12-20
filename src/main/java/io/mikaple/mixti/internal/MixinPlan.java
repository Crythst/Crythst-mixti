package io.mikaple.mixti.internal;

/** One mixin registered for one target class. */
public record MixinPlan(MixinDefinition definition, String helperInternalName,
                        String targetInternalName, int priority, long sequence,
                        String owner) {
}
