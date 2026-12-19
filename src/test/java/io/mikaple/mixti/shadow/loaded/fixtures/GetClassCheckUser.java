package io.mikaple.mixti.shadow.loaded.fixtures;

/** Bytecode contains getClass() == LoadedSchemaTarget.class; used for warning detector test. */
public final class GetClassCheckUser {
    public boolean isExactTarget(Object object) {
        return object.getClass() == LoadedSchemaTarget.class;
    }
}
