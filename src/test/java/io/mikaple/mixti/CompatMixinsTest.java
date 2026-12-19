package io.mikaple.mixti;

import io.mikaple.mixti.test.mixins.CompatMixins;
import io.mikaple.mixti.test.targets.CompatTarget;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CompatMixinsTest {
    @Test
    void lambdasConstructorsSharesAndSpongeStyleWork() {
        CompatTarget target = new CompatTarget(3);
        MixtiRuntime.register(CompatMixins.LambdaAndConstructorMixin.class);
        assertEquals(6, target.get());
        assertEquals(7, target.lambdaUse());
        // Constructor injection applies to instances constructed after registration.
        CompatTarget after = new CompatTarget(4);
        assertEquals(4, after.observed);
        assertEquals(8, after.get());

        MixtiRuntime.register(CompatMixins.WrapSharedMixin.class);
        // first max(5,1)=5, and stores 5+100=105 into the share.
        // second call original max(5,2)=5 + share 105 => 110; total 5 + 110 = 115.
        assertEquals(115, target.wrapShared(5));

        MixtiRuntime.register(CompatMixins.SpongeStyleMixin.class);
        assertEquals(11, target.get());
    }
}
