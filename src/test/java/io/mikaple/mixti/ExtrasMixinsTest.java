package io.mikaple.mixti;

import io.mikaple.mixti.test.IsolatedLoader;
import io.mikaple.mixti.test.mixins.ExtrasMixins;
import io.mikaple.mixti.test.targets.ExtrasTarget;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtrasMixinsTest {
    @Test
    void mixinExtrasAndSpongeInjectorsWork() {
        ExtrasTarget t = new ExtrasTarget();
        MixtiRuntime.register(ExtrasMixins.WrapOperationStaticMixin.class);
        MixtiRuntime.register(ExtrasMixins.WrapOperationInstanceMixin.class);
        MixtiRuntime.register(ExtrasMixins.WrapWithConditionMixin.class);
        MixtiRuntime.register(ExtrasMixins.ModifyExpressionValueMixin.class);
        MixtiRuntime.register(ExtrasMixins.ModifyReturnValueMixin.class);
        MixtiRuntime.register(ExtrasMixins.ModifyReceiverMixin.class);
        MixtiRuntime.register(ExtrasMixins.ModifyVariableMixin.class);
        MixtiRuntime.register(ExtrasMixins.ModifyArgMixin.class);
        MixtiRuntime.register(ExtrasMixins.ModifyArgsMixin.class);
        MixtiRuntime.register(ExtrasMixins.ModifyConstantMixin.class);
        MixtiRuntime.register(ExtrasMixins.ShareMixin.class);
        MixtiRuntime.register(ExtrasMixins.LocalSugarMixin.class);

        // WrapOperation static: max(x+1, 3) + 100
        assertEquals(106, t.staticCall(5));
        // WrapOperation instance: (" abc ".trim() + "!").toUpperCase() + "?" -> "ABC!?"
        assertEquals("ABC!?", t.instanceCall(" abc "));
        // WrapWithCondition false skips max -> 0 + 10; true keeps max + 10
        assertEquals(10, t.wrapCondition(1));
        assertEquals(210, t.wrapCondition(200));
        // ModifyExpressionValue on min: max(5,1) + min(5,2)*10 = 5 + 20
        assertEquals(25, t.modifyExpression(5));
        // ModifyReturnValue: 3*2 + 1
        assertEquals(7, t.modifyReturn(3));
        // ModifyReceiver: trim called on "[  abc  ]" -> unchanged
        assertEquals("[  abc  ]", t.modifyReceiver("  abc  "));
        // ModifyVariable: argsOnly/index 2 + @Local
        assertEquals(10, t.modifyVariable("double", 5));
        assertEquals(5, t.modifyVariable("plain", 5));
        // ModifyArg index 0: max(100+50, 100)
        assertEquals(150, t.modifyArg(100));
        // ModifyArgs: max(10+20, 50)
        assertEquals(50, t.modifyArgs(10));
        // ModifyConstant: 1 + 100
        assertEquals(101, t.modifyConstant(1));
        // Share: shared(7) = 7+7 = 14; + seen(7)*100 = 714
        assertEquals(714, t.shared(7));
        // @Local captures local x+10 at Math.max invoke
        assertEquals(15, t.localSugar(5));
        assertEquals(15, t.getObserved());
    }

    @Test
    void wrapMethodAndAccessorInvokerWorkWhenTargetIsNotLoadedYet() throws Exception {
        try (IsolatedLoader loader = new IsolatedLoader()) {
            MixtiRuntime.register(loader, "io.mikaple.mixti.test.mixins.ExtrasMixins$WrapMethodMixin");
            Class<?> wrapTarget = Class.forName("io.mikaple.mixti.test.targets.WrapTarget", true, loader);
            Object wrapInstance = wrapTarget.getConstructor().newInstance();
            Method compute = wrapTarget.getMethod("compute", int.class);
            assertEquals(40, compute.invoke(wrapInstance, 3));
        }
        try (IsolatedLoader loader = new IsolatedLoader()) {
            MixtiRuntime.register(loader, "io.mikaple.mixti.test.mixins.ExtrasMixins$AccessTargetMixin");
            Class<?> targetClass = Class.forName("io.mikaple.mixti.test.targets.AccessTarget", true, loader);
            Class<?> accessorIface = Class.forName("io.mikaple.mixti.test.mixins.ExtrasMixins$AccessTargetMixin",
                    false, loader);
            Object instance = targetClass.getConstructor().newInstance();
            assertTrue(accessorIface.isInstance(instance));
            assertEquals(5, accessorIface.getMethod("getSecret").invoke(instance));
            accessorIface.getMethod("setSecret", int.class).invoke(instance, 9);
            assertEquals(9, targetClass.getMethod("publicSecret").invoke(instance));
            assertEquals(12, accessorIface.getMethod("callSecretMethod", int.class).invoke(instance, 3));
        }
    }

    @Test
    void schemaChangingMixinRejectsAlreadyLoadedTarget() {
        ExtrasTarget t = new ExtrasTarget();
        assertEquals(4, t.add(1, 3));
        assertThrows(MixtiException.class, () -> MixtiRuntime.register(ExtrasMixins.LoadedSchemaMixin.class));
    }
}
