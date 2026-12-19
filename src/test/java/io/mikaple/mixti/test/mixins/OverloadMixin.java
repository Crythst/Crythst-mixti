package io.mikaple.mixti.test.mixins;

import io.mikaple.mixti.At;
import io.mikaple.mixti.Inject;
import io.mikaple.mixti.Mixti;
import io.mikaple.mixti.callback.CallbackInfoReturnable;
import io.mikaple.mixti.test.targets.OverloadTarget;

@Mixti(OverloadTarget.class)
public abstract class OverloadMixin {
    @Inject(method = "foo", at = @At("HEAD"), cancellable = true)
    private void head(String s, CallbackInfoReturnable<Integer> cir) {
        cir.setReturnValue(100);
        cir.cancel();
    }
}
