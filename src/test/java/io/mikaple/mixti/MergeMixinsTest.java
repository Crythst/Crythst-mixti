package io.mikaple.mixti;

import io.mikaple.mixti.test.IsolatedLoader;
import io.mikaple.mixti.test.mixins.OverloadMixin;
import io.mikaple.mixti.test.targets.OverloadTarget;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MergeMixinsTest {
    @Test
    void mixinInterfacesAndNonPrivateMethodsAreMergedIntoUnloadedTarget() throws Exception {
        try (IsolatedLoader loader = new IsolatedLoader()) {
            MixtiRuntime.register(loader, "io.mikaple.mixti.test.mixins.MergeMixin");
            Class<?> targetClass = Class.forName("io.mikaple.mixti.test.targets.MergeTarget", true, loader);
            Class<?> api = Class.forName("io.mikaple.mixti.test.mixins.MergeApi", false, loader);
            Object instance = targetClass.getConstructor().newInstance();
            assertTrue(api.isInstance(instance));
            Method added = targetClass.getMethod("addedMethod", int.class);
            assertEquals(15, added.invoke(instance, 5));
            Method inherited = targetClass.getMethod("inherited", int.class);
            assertEquals(6, inherited.invoke(instance, 3));
        }
    }

    @Test
    void bareMethodSelectorResolvesOverloadUsingHandlerParameterTypes() {
        OverloadTarget target = new OverloadTarget();
        MixtiRuntime.register(OverloadMixin.class);
        assertEquals(100, target.foo("abc"));
        assertEquals(5, target.foo(Integer.valueOf(5)));
    }
}
