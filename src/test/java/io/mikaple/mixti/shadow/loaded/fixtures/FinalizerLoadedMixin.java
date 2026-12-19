package io.mikaple.mixti.shadow.loaded.fixtures;

import io.mikaple.mixti.Accessor;
import io.mikaple.mixti.Mixti;

@Mixti(FinalizerLoadedTarget.class)
public interface FinalizerLoadedMixin {
    @Accessor("secret")
    int getSecret();
}
