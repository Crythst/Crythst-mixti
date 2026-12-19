package io.mikaple.mixti.test.mixins;

import io.mikaple.mixti.At;
import io.mikaple.mixti.Inject;
import io.mikaple.mixti.Mixti;
import io.mikaple.mixti.Overwrite;
import io.mikaple.mixti.Redirect;
import io.mikaple.mixti.Shadow;
import io.mikaple.mixti.Unique;
import io.mikaple.mixti.callback.CallbackInfo;
import io.mikaple.mixti.callback.CallbackInfoReturnable;
import io.mikaple.mixti.test.targets.Greeter;
import io.mikaple.mixti.test.targets.UniqueTarget;

public final class GreeterMixins {
    private GreeterMixins() {
    }

    @Mixti(Greeter.class)
    public abstract static class AddHeadMixin {
        @Inject(method = "add(II)I", at = @At("HEAD"), cancellable = true)
        private void head(int a, int b, CallbackInfoReturnable<Integer> cir) {
            if (a < 0) {
                cir.cancel();
            }
        }
    }

    @Mixti(Greeter.class)
    public abstract static class AddReturnMixin {
        @Inject(method = "add(II)I", at = @At("RETURN"))
        private void ret(CallbackInfoReturnable<Integer> cir) {
            cir.setReturnValue(cir.getReturnValue() * 10);
        }
    }

    @Mixti(Greeter.class)
    public abstract static class ShadowFieldMixin {
        @Shadow
        private int count;

        @Inject(method = "bump(I)V", at = @At("HEAD"))
        private void beforeBump(int delta) {
            count += 100;
        }

        @Inject(method = "compute(J)J", at = @At("HEAD"))
        private void beforeCompute(long x) {
            count++;
        }
    }

    @Mixti(Greeter.class)
    public abstract static class ShadowMethodMixin {
        @Shadow
        private int localHelper(int x) {
            return 0;
        }

        @Inject(method = "callHelper(I)I", at = @At("RETURN"))
        private void afterCallHelper(int x, CallbackInfoReturnable<Integer> cir) {
            cir.setReturnValue(cir.getReturnValue() + localHelper(1));
        }
    }

    @Mixti(Greeter.class)
    public abstract static class RedirectMixin {
        @Redirect(method = "greet(Ljava/lang/String;)Ljava/lang/String;",
                at = @At(value = "INVOKE",
                        target = "Ljava/lang/String;valueOf(I)Ljava/lang/String;"))
        private String redirectValueOf(int length) {
            return "N=" + length;
        }
    }

    @Mixti(Greeter.class)
    public abstract static class OverwriteMixin {
        @Overwrite
        private int overwriteMe(int x) {
            return x * 100;
        }
    }

    @Mixti(Greeter.class)
    public abstract static class StaticInjectMixin {
        @Shadow
        private static int staticCounter;

        @Inject(method = "staticAdd(II)I", at = @At("HEAD"))
        private static void beforeStatic(int a, int b, CallbackInfoReturnable<Integer> cir) {
            staticCounter += a + b;
        }
    }

    @Mixti(UniqueTarget.class)
    public abstract static class UniqueTargetMixin {
        @Unique
        private int counter;

        @Inject(method = "read()I", at = @At("HEAD"), cancellable = true)
        private void head(CallbackInfoReturnable<Integer> cir) {
            counter += 3;
            cir.setReturnValue(counter);
            cir.cancel();
        }
    }
}
