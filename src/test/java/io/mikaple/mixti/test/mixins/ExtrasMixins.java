package io.mikaple.mixti.test.mixins;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.ModifyReceiver;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalIntRef;
import io.mikaple.mixti.Accessor;
import io.mikaple.mixti.At;
import io.mikaple.mixti.Inject;
import io.mikaple.mixti.Invoker;
import io.mikaple.mixti.Mixti;
import io.mikaple.mixti.Shadow;
import io.mikaple.mixti.callback.CallbackInfoReturnable;
import io.mikaple.mixti.test.targets.ExtrasTarget;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

public final class ExtrasMixins {
    private ExtrasMixins() {
    }

    @Mixti(ExtrasTarget.class)
    public abstract static class WrapOperationStaticMixin {
        @WrapOperation(method = "staticCall(I)I",
                at = @org.spongepowered.asm.mixin.injection.At(value = "INVOKE",
                        target = "Ljava/lang/Math;max(II)I"))
        private int wrapMax(int a, int b, Operation<Integer> original) {
            return original.call(a + 1, b) + 100;
        }
    }

    @Mixti(ExtrasTarget.class)
    public abstract static class WrapOperationInstanceMixin {
        @WrapOperation(method = "instanceCall(Ljava/lang/String;)Ljava/lang/String;",
                at = @org.spongepowered.asm.mixin.injection.At(value = "INVOKE",
                        target = "Ljava/lang/String;toUpperCase()Ljava/lang/String;"))
        private String wrapUpper(String receiver, Operation<String> original) {
            return original.call(receiver + "!") + "?";
        }
    }

    @Mixti(ExtrasTarget.class)
    public abstract static class WrapWithConditionMixin {
        @WrapWithCondition(method = "wrapCondition(I)I",
                at = @org.spongepowered.asm.mixin.injection.At(value = "INVOKE",
                        target = "Ljava/lang/Math;max(II)I"))
        private boolean allowMax(int a, int b) {
            return a > 100;
        }
    }

    @Mixti(ExtrasTarget.class)
    public abstract static class ModifyExpressionValueMixin {
        @ModifyExpressionValue(method = "modifyExpression(I)I",
                at = @org.spongepowered.asm.mixin.injection.At(value = "INVOKE",
                        target = "Ljava/lang/Math;min(II)I"))
        private int changeMin(int original) {
            return original * 10;
        }
    }

    @Mixti(ExtrasTarget.class)
    public abstract static class ModifyReturnValueMixin {
        @ModifyReturnValue(method = "modifyReturn(I)I",
                at = @org.spongepowered.asm.mixin.injection.At("RETURN"))
        private int changeReturn(int original) {
            return original + 1;
        }
    }

    @Mixti(ExtrasTarget.class)
    public abstract static class ModifyReceiverMixin {
        @ModifyReceiver(method = "modifyReceiver(Ljava/lang/String;)Ljava/lang/String;",
                at = @org.spongepowered.asm.mixin.injection.At(value = "INVOKE",
                        target = "Ljava/lang/String;trim()Ljava/lang/String;"))
        private String changeReceiver(String receiver) {
            return "[" + receiver + "]";
        }
    }

    @Mixti(ExtrasTarget.class)
    public abstract static class ModifyVariableMixin {
        @ModifyVariable(method = "modifyVariable(Ljava/lang/String;I)I",
                at = @org.spongepowered.asm.mixin.injection.At("HEAD"),
                argsOnly = true, index = 2)
        private int changeN(int n, @Local(argsOnly = true) String tag) {
            return "double".equals(tag) ? n * 2 : n;
        }
    }

    @Mixti(ExtrasTarget.class)
    public abstract static class ModifyArgMixin {
        @ModifyArg(method = "modifyArg(I)I",
                at = @org.spongepowered.asm.mixin.injection.At(value = "INVOKE",
                        target = "Ljava/lang/Math;max(II)I"),
                index = 0)
        private int changeArg(int x) {
            return x + 50;
        }
    }

    @Mixti(ExtrasTarget.class)
    public abstract static class ModifyArgsMixin {
        @ModifyArgs(method = "modifyArgs(I)I",
                at = @org.spongepowered.asm.mixin.injection.At(value = "INVOKE",
                        target = "Ljava/lang/Math;max(II)I"))
        private void changeArgs(Args args) {
            args.set(0, args.<Integer>get(0) + 20);
            args.set(1, 50);
        }
    }

    @Mixti(ExtrasTarget.class)
    public abstract static class ModifyConstantMixin {
        @ModifyConstant(method = "modifyConstant(I)I", constant = @Constant(intValue = 7))
        private int changeConstant(int constant) {
            return 100;
        }
    }

    @Mixti(ExtrasTarget.class)
    public abstract static class ShareMixin {
        @Inject(method = "shared(I)I",
                at = @At(value = "INVOKE",
                        target = "Ljava/lang/Math;max(II)I", ordinal = 0))
        private void first(int x, @Share("seen") LocalIntRef seen) {
            seen.set(x);
        }

        @Inject(method = "shared(I)I", at = @At("RETURN"),
                cancellable = true)
        private void ret(int x, @Share("seen") LocalIntRef seen, CallbackInfoReturnable<Integer> cir) {
            cir.setReturnValue(cir.getReturnValue() + seen.get() * 100);
        }
    }

    @Mixti(ExtrasTarget.class)
    public abstract static class LocalSugarMixin {
        @Shadow
        private int observed;

        @Inject(method = "localSugar(I)I",
                at = @At(value = "INVOKE",
                        target = "Ljava/lang/Math;max(II)I"))
        private void capture(@Local(index = 2) int local) {
            observed = local;
        }
    }

    @Mixti(targets = "io.mikaple.mixti.test.targets.WrapTarget")
    public abstract static class WrapMethodMixin {
        @com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod(method = "compute(I)I")
        private int wrapCompute(int x, Operation<Integer> original) {
            return original.call(x) * 10;
        }
    }

    @Mixti(targets = "io.mikaple.mixti.test.targets.AccessTarget")
    public interface AccessTargetMixin {
        @Accessor("secret")
        int getSecret();

        @Accessor("secret")
        void setSecret(int value);

        @Invoker("secretMethod")
        int callSecretMethod(int a);
    }

    @Mixti(ExtrasTarget.class)
    public interface LoadedSchemaMixin {
        @Accessor("observed")
        int getObservedViaAccessor();
    }
}
