package io.mikaple.mixti.shadow.loaded.fixtures;

import io.mikaple.mixti.Accessor;
import io.mikaple.mixti.Mixti;

@Mixti(FinalLoadedTarget.class)
public interface FinalLoadedMixin extends FinalLoadedApi {
    @Override
    @Accessor("secret")
    int getSecret();
}
