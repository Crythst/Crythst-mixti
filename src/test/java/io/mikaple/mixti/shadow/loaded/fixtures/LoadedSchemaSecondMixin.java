package io.mikaple.mixti.shadow.loaded.fixtures;

import io.mikaple.mixti.Mixti;

@Mixti(LoadedSchemaTarget.class)
public abstract class LoadedSchemaSecondMixin implements LoadedSchemaSecondApi {
    @Override
    public int twice(int x) {
        return x * 2;
    }
}
