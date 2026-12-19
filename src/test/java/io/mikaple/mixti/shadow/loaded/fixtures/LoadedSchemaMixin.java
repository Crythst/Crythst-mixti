package io.mikaple.mixti.shadow.loaded.fixtures;

import io.mikaple.mixti.Accessor;
import io.mikaple.mixti.At;
import io.mikaple.mixti.Inject;
import io.mikaple.mixti.Invoker;
import io.mikaple.mixti.Mixti;
import io.mikaple.mixti.Overwrite;
import io.mikaple.mixti.Shadow;
import io.mikaple.mixti.Unique;
import io.mikaple.mixti.callback.CallbackInfoReturnable;

@Mixti(LoadedSchemaTarget.class)
public abstract class LoadedSchemaMixin implements LoadedSchemaApi {
    @Shadow
    private int value;

    @Shadow
    private int secret;

    @Unique
    private int sideCounter;

    @Override
    public int added(int x) {
        return value + x;
    }

    @Accessor("secret")
    public abstract int getSecret();

    @Accessor("secret")
    public abstract void setSecret(int value);

    @Invoker("hidden")
    public abstract int callHidden(int x);

    @Shadow
    private int hiddenShadowMethod(int x) {
        return 0;
    }

    public int viaShadow(int x) {
        return hiddenShadowMethod(x) + value;
    }

    public int sideCounter() {
        return sideCounter;
    }

    @Inject(method = "greet(Ljava/lang/String;)Ljava/lang/String;", at = @At("RETURN"))
    private void afterGreet(String s, CallbackInfoReturnable<String> cir) {
        cir.setReturnValue(cir.getReturnValue() + "!");
    }

    @Inject(method = "bump(I)I", at = @At("HEAD"))
    private void beforeBump(int delta) {
        sideCounter += delta;
    }

    @Overwrite
    private int compute(int x) {
        return x * 10 + value;
    }
}
