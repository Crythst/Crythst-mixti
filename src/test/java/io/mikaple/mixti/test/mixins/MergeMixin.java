package io.mikaple.mixti.test.mixins;

import io.mikaple.mixti.At;
import io.mikaple.mixti.Inject;
import io.mikaple.mixti.Mixti;
import io.mikaple.mixti.Shadow;
import io.mikaple.mixti.callback.CallbackInfoReturnable;
import io.mikaple.mixti.test.targets.OverloadTarget;

@Mixti(targets = "io.mikaple.mixti.test.targets.MergeTarget")
public abstract class MergeMixin implements MergeApi {
    @Shadow
    private int value;

    @Override
    public int addedMethod(int a) {
        return value + a;
    }

    public int inherited(int x) {
        return x * 2;
    }
}
