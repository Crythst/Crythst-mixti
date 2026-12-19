package io.mikaple.mixti;

import io.mikaple.mixti.test.mixins.OpsMixins;
import io.mikaple.mixti.test.targets.ErrorTarget;
import io.mikaple.mixti.test.targets.OpsTarget;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OpsMixinsTest {
    @Test
    void tailInvokeRedirectOverwriteAndVoidCallbacks() {
        OpsTarget target = new OpsTarget();
        assertEquals(5, target.multiReturn(5));

        MixtiRuntime.register(OpsMixins.TailInjectMixin.class);
        assertEquals(-1, target.multiReturn(-5));
        assertEquals(1007, target.multiReturn(7));

        MixtiRuntime.register(OpsMixins.InvokeInjectMixin.class);
        assertEquals(9, target.invokeHook(9));
        assertEquals(10, target.getHookCount());

        MixtiRuntime.register(OpsMixins.ReceiverRedirectMixin.class);
        assertEquals(310, target.receiverRedirect(3));

        MixtiRuntime.register(OpsMixins.StaticOverwriteMixin.class);
        assertEquals(21, OpsTarget.staticOverwrite(3));

        MixtiRuntime.register(OpsMixins.VoidMixin.class);
        target.callVoid("block");
        assertEquals("", target.getLog());
        target.callVoid("ok");
        assertEquals("ok!", target.getLog());

        MixtiRuntime.register(OpsMixins.LongReturnMixin.class);
        assertEquals(99L, target.doubleMe(-3));
        assertEquals(10L, target.doubleMe(5));
    }

    @Test
    void cancellableInvokeInjectsReturnEarly() {
        OpsTarget target = new OpsTarget();
        MixtiRuntime.register(OpsMixins.CancellableInvokeMixin.class);

        StringBuilder sb = new StringBuilder();
        target.invokeVoid(sb, 3);
        assertEquals("after", sb.toString());
        target.invokeVoid(sb, -3);
        assertEquals("after", sb.toString());

        assertEquals(6, target.invokeNonVoid(5));
        assertEquals(99, target.invokeNonVoid(-1));
        assertEquals(6, target.invokeNonVoidAfter(5));
        assertEquals(77, target.invokeNonVoidAfter(-1));
    }

    @Test
    void invalidMixinFailsLoudlyAndRollsBackPlan() {
        ErrorTarget target = new ErrorTarget();
        assertEquals(7, target.value());

        assertThrows(MixtiException.class, () -> MixtiRuntime.register(OpsMixins.BadMixin.class));
        assertEquals(7, target.value());

        // The failed registration must not mark the mixin as already registered.
        assertThrows(MixtiException.class, () -> MixtiRuntime.register(OpsMixins.BadMixin.class));
    }
}
