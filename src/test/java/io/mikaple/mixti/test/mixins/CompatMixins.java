package io.mikaple.mixti.test.mixins;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalIntRef;
import io.mikaple.mixti.At;
import io.mikaple.mixti.Inject;
import io.mikaple.mixti.Mixti;
import io.mikaple.mixti.Shadow;
import io.mikaple.mixti.callback.CallbackInfo;
import io.mikaple.mixti.callback.CallbackInfoReturnable;
import io.mikaple.mixti.test.targets.CompatTarget;
import org.spongepowered.asm.mixin.Mixin;

import java.util.function.IntSupplier;

public final class CompatMixins {
    private CompatMixins() {
    }

    @Mixti(CompatTarget.class)
    public abstract static class LambdaAndConstructorMixin {
        @Shadow
        private int value;

        @Shadow
        private int observed;

        @Inject(method = "<init>(I)V", at = @At("RETURN"))
        private void afterCtor(int x, CallbackInfo ci) {
            observed = x;
        }

        @Inject(method = "lambdaUse()I", at = @At("HEAD"), cancellable = true)
        private void lambdaHead(CallbackInfoReturnable<Integer> cir) {
            IntSupplier supplier = () -> value + 1;
            cir.setReturnValue(supplier.getAsInt());
            cir.cancel();
        }
    }

    @Mixti(CompatTarget.class)
    public abstract static class WrapSharedMixin {
        @Inject(method = "wrapShared(I)I",
                at = @At(value = "INVOKE", target = "Ljava/lang/Math;max(II)I", ordinal = 0))
        private void first(int x, @Share("v") LocalIntRef ref) {
            ref.set(x + 100);
        }

        @WrapOperation(method = "wrapShared(I)I",
                at = @org.spongepowered.asm.mixin.injection.At(value = "INVOKE",
                        target = "Ljava/lang/Math;max(II)I", ordinal = 1))
        private int second(int a, int b, Operation<Integer> original, @Share("v") LocalIntRef ref) {
            return original.call(a, b) + ref.get();
        }
    }

    // Original SpongePowered Mixin annotations + callback types work directly.
    @Mixin(CompatTarget.class)
    public abstract static class SpongeStyleMixin {
        @org.spongepowered.asm.mixin.injection.Inject(
                method = "get()I",
                at = @org.spongepowered.asm.mixin.injection.At("RETURN"),
                cancellable = true)
        private void spongeReturn(org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Integer> cir) {
            cir.setReturnValue(cir.getReturnValue() + 5);
        }
    }
}
