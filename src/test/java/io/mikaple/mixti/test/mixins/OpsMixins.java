package io.mikaple.mixti.test.mixins;

import io.mikaple.mixti.At;
import io.mikaple.mixti.Inject;
import io.mikaple.mixti.Mixti;
import io.mikaple.mixti.Overwrite;
import io.mikaple.mixti.Redirect;
import io.mikaple.mixti.Shadow;
import io.mikaple.mixti.callback.CallbackInfo;
import io.mikaple.mixti.callback.CallbackInfoReturnable;
import io.mikaple.mixti.test.targets.ErrorTarget;
import io.mikaple.mixti.test.targets.OpsTarget;

public final class OpsMixins {
    private OpsMixins() {
    }

    @Mixti(OpsTarget.class)
    public abstract static class TailInjectMixin {
        @Inject(method = "multiReturn(I)I", at = @At("TAIL"))
        private void tail(CallbackInfoReturnable<Integer> cir) {
            cir.setReturnValue(cir.getReturnValue() + 1000);
        }
    }

    @Mixti(OpsTarget.class)
    public abstract static class InvokeInjectMixin {
        @Shadow
        private int hookCount;

        @Inject(method = "invokeHook(I)I",
                at = @At(value = "INVOKE", target = "Ljava/lang/Math;max(II)I", shift = "BEFORE"))
        private void beforeMax(int x) {
            hookCount += x;
        }

        @Inject(method = "invokeHook(I)I",
                at = @At(value = "INVOKE", target = "Ljava/lang/Math;max(II)I", shift = "AFTER"))
        private void afterMax(int x) {
            hookCount += 1;
        }
    }

    @Mixti(OpsTarget.class)
    public abstract static class ReceiverRedirectMixin {
        @Redirect(method = "receiverRedirect(I)I",
                at = @At(value = "INVOKE", target = "Ljava/lang/Integer;compareTo(Ljava/lang/Integer;)I"))
        private int redirectCompare(Integer receiver, Integer arg) {
            return receiver.intValue() * 100 + arg.intValue();
        }
    }

    @Mixti(OpsTarget.class)
    public abstract static class StaticOverwriteMixin {
        @Overwrite
        private static int staticOverwrite(int x) {
            return x * 7;
        }
    }

    @Mixti(OpsTarget.class)
    public abstract static class VoidMixin {
        @Shadow
        private StringBuilder log;

        @Inject(method = "callVoid(Ljava/lang/String;)V", at = @At("HEAD"), cancellable = true)
        private void head(String s, CallbackInfo ci) {
            if ("block".equals(s)) {
                ci.cancel();
            }
        }

        @Inject(method = "callVoid(Ljava/lang/String;)V", at = @At("RETURN"))
        private void ret(CallbackInfo ci) {
            log.append("!");
        }
    }

    @Mixti(OpsTarget.class)
    public abstract static class LongReturnMixin {
        @Inject(method = "doubleMe(J)J", at = @At("HEAD"), cancellable = true)
        private void head(long v, CallbackInfoReturnable<Long> cir) {
            if (v < 0) {
                cir.setReturnValue(99L);
                cir.cancel();
            }
        }
    }

    @Mixti(OpsTarget.class)
    public abstract static class CancellableInvokeMixin {
        @Inject(method = "invokeVoid(Ljava/lang/StringBuilder;I)V",
                at = @At(value = "INVOKE", target = "Ljava/lang/String;valueOf(I)Ljava/lang/String;",
                        shift = "AFTER"),
                cancellable = true)
        private void afterValueOf(StringBuilder sb, int x, CallbackInfo ci) {
            if (x < 0) {
                ci.cancel();
            }
        }

        @Inject(method = "invokeNonVoid(I)I",
                at = @At(value = "INVOKE", target = "Ljava/lang/Math;max(II)I", shift = "BEFORE"),
                cancellable = true)
        private void beforeMax(int x, CallbackInfoReturnable<Integer> cir) {
            if (x < 0) {
                cir.setReturnValue(99);
                cir.cancel();
            }
        }

        @Inject(method = "invokeNonVoidAfter(I)I",
                at = @At(value = "INVOKE", target = "Ljava/lang/Math;max(II)I", shift = "AFTER"),
                cancellable = true)
        private void afterMax(int x, CallbackInfoReturnable<Integer> cir) {
            if (x < 0) {
                cir.setReturnValue(77);
                cir.cancel();
            }
        }
    }

    @Mixti(ErrorTarget.class)
    public abstract static class BadMixin {
        @Inject(method = "value()I", at = @At("HEAD"))
        private void bad(CallbackInfo wrongTypeForNonVoidMethod) {
        }
    }
}
