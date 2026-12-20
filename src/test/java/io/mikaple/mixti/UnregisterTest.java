package io.mikaple.mixti;

import io.mikaple.mixti.callback.CallbackInfoReturnable;
import io.mikaple.mixti.test.IsolatedLoader;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;

class UnregisterTest {
    @Mixti(UnregisterTarget.class)
    public abstract static class AddTenMixin {
        @Inject(method = "value()I", at = @At("RETURN"))
        private void ret(CallbackInfoReturnable<Integer> cir) {
            cir.setReturnValue(cir.getReturnValue() + 10);
        }
    }

    @Test
    void unregisterOwnerRestoresOriginalBehaviorAndAllowsReRegister() {
        assertEquals(1, new UnregisterTarget().value());

        MixtiRuntime.register(AddTenMixin.class, "owner-a");
        assertEquals(11, new UnregisterTarget().value());

        int removed = MixtiRuntime.unregisterOwner("owner-a");
        assertEquals(1, removed);
        assertEquals(1, new UnregisterTarget().value());
        assertEquals(0, MixtiRuntime.unregisterOwner("owner-a"));

        MixtiRuntime.register(AddTenMixin.class, "owner-b");
        assertEquals(11, new UnregisterTarget().value());
        assertEquals(1, MixtiRuntime.unregisterOwner("owner-b"));
        assertEquals(1, new UnregisterTarget().value());
    }

    @Test
    void unregisterKeepsMergedOverrideDelegatingToSuperclass() throws Exception {
        try (IsolatedLoader loader = new IsolatedLoader()) {
            MixtiRuntime.register(loader, "io.mikaple.mixti.test.mixins.MergeMixin", "owner-merge");
            Class<?> targetClass = Class.forName("io.mikaple.mixti.test.targets.MergeTarget", true, loader);
            Object instance = targetClass.getConstructor().newInstance();
            Method inherited = targetClass.getMethod("inherited", int.class);
            Method added = targetClass.getMethod("addedMethod", int.class);
            assertEquals(6, inherited.invoke(instance, 3));
            assertEquals(15, added.invoke(instance, 5));

            assertEquals(1, MixtiRuntime.unregisterOwner("owner-merge"));
            assertEquals(3, inherited.invoke(instance, 3),
                    "retained merged override must forward to the superclass implementation");
            assertEquals(0, added.invoke(instance, 5),
                    "retained schema methods without a superclass implementation keep a default stub");
        }
    }
}
