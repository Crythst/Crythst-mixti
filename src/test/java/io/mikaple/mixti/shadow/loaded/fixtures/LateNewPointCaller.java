package io.mikaple.mixti.shadow.loaded.fixtures;

/** Intentionally loaded AFTER rewriteNewPoints: its NEW point stays T (missed new point). */
public class LateNewPointCaller {
    public LoadedSchemaTarget make(int value) {
        return new LoadedSchemaTarget(value);
    }
}
