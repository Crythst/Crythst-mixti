package io.mikaple.mixti.test.mixins;

import com.llamalad7.mixinextras.expression.Definition;
import com.llamalad7.mixinextras.expression.Expression;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import io.mikaple.mixti.At;
import io.mikaple.mixti.Inject;
import io.mikaple.mixti.Mixti;
import io.mikaple.mixti.Redirect;
import io.mikaple.mixti.callback.CallbackInfoReturnable;
import io.mikaple.mixti.test.targets.AdvancedTarget;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

public final class AdvancedMixins {
    private AdvancedMixins() {
    }

    @Mixti(AdvancedTarget.class)
    public abstract static class ConstructorInitMixin {
        private int initializedField = 42;

        @Inject(method = "get()I", at = @At("HEAD"), cancellable = true)
        private void head(CallbackInfoReturnable<Integer> cir) {
            cir.setReturnValue(initializedField);
        }
    }

    @Mixti(AdvancedTarget.class)
    public abstract static class StoreVariableMixin {
        @ModifyVariable(method = "storeLoad(I)I",
                at = @org.spongepowered.asm.mixin.injection.At(value = "STORE"),
                name = "y")
        private int modifyStore(int y) {
            return y + 10;
        }
    }

    @Mixti(AdvancedTarget.class)
    public abstract static class LoadVariableMixin {
        @ModifyVariable(method = "loadMethod(I)I",
                at = @org.spongepowered.asm.mixin.injection.At(value = "LOAD", ordinal = 0),
                argsOnly = true, name = "x")
        private int modifyLoad(int x) {
            return x + 5;
        }
    }

    @Mixti(AdvancedTarget.class)
    public abstract static class RedirectNewMixin {
        @Redirect(method = "make()Ljava/lang/String;",
                at = @At(value = "NEW", target = "(Ljava/lang/String;)Ljava/lang/StringBuilder;"))
        private static StringBuilder replaceNew(String value) {
            return new StringBuilder(value + "b");
        }
    }

    @Mixti(AdvancedTarget.class)
    public abstract static class FieldExpressionMixin {
        @ModifyExpressionValue(method = "fieldValue()I",
                at = @org.spongepowered.asm.mixin.injection.At(value = "FIELD",
                        target = "Lio/mikaple/mixti/test/targets/AdvancedTarget;field:I"))
        private int modifyField(int value) {
            return value * 3;
        }
    }

    @Mixti(AdvancedTarget.class)
    public abstract static class InstanceofExpressionMixin {
        @Definition(id = "String", type = String.class)
        @Expression("? instanceof String")
        @ModifyExpressionValue(method = "isString(Ljava/lang/Object;)Z",
                at = @org.spongepowered.asm.mixin.injection.At(value = "MIXINEXTRAS:EXPRESSION"))
        private boolean invert(boolean value) {
            return !value;
        }
    }
}
