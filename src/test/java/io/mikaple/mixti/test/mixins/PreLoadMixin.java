package io.mikaple.mixti.test.mixins;

import io.mikaple.mixti.At;
import io.mikaple.mixti.Inject;
import io.mikaple.mixti.Mixti;
import io.mikaple.mixti.callback.CallbackInfoReturnable;

@Mixti(targets = "io.mikaple.mixti.test.targets.PreLoadTarget")
public abstract class PreLoadMixin {
    private static final int OFFSET = 40;

    @Inject(method = "hello(I)I", at = @At("HEAD"), cancellable = true)
    private void head(int x, CallbackInfoReturnable<Integer> cir) {
        // Just call a helper method on the mixin to exercise own-method rewriting.
        if (x == 2) {
            cir.setReturnValue(x + OFFSET);
            cir.cancel();
        }
    }

    @Inject(method = "hello(I)I", at = @At("RETURN"))
    private void ret(CallbackInfoReturnable<Integer> cir) {
        cir.setReturnValue(cir.getReturnValue() + 100);
    }
}
