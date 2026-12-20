package io.mikaple.mixti;

import io.mikaple.mixti.test.mixins.AdvancedMixins;
import io.mikaple.mixti.test.targets.AdvancedTarget;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdvancedMixinsTest {
    @Test
    void constructorInitAndVariableStores() {
        // Fresh target per feature is unnecessary: all mixins target disjoint methods.
        MixtiRuntime.register(AdvancedMixins.ConstructorInitMixin.class);
        AdvancedTarget target = new AdvancedTarget();
        assertEquals(42, target.get());
    }

    @Test
    void loadAndStoreModifyVariable() {
        AdvancedTarget target = new AdvancedTarget();
        assertEquals(6, target.storeLoad(2));
        MixtiRuntime.register(AdvancedMixins.StoreVariableMixin.class);
        assertEquals(26, target.storeLoad(2));

        assertEquals(4, target.loadMethod(2));
        MixtiRuntime.register(AdvancedMixins.LoadVariableMixin.class);
        assertEquals(14, target.loadMethod(2));
    }

    @Test
    void redirectNewFieldAndExpressions() {
        AdvancedTarget target = new AdvancedTarget();
        assertEquals("a", target.make());
        MixtiRuntime.register(AdvancedMixins.RedirectNewMixin.class);
        assertEquals("ab", target.make());

        assertEquals(5, target.fieldValue());
        MixtiRuntime.register(AdvancedMixins.FieldExpressionMixin.class);
        assertEquals(15, target.fieldValue());

        assertTrue(target.isString("x"));
        assertFalse(target.isString(1));
        MixtiRuntime.register(AdvancedMixins.InstanceofExpressionMixin.class);
        assertFalse(target.isString("x"));
        assertTrue(target.isString(1));
    }
}
