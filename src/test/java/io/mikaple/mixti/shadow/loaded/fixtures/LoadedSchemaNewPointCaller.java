package io.mikaple.mixti.shadow.loaded.fixtures;

/** Loaded before prepare; its NEW point must be rewritten by retransformClasses. */
public class LoadedSchemaNewPointCaller {
    public LoadedSchemaTarget make(int value) {
        return new LoadedSchemaTarget(value);
    }
}
