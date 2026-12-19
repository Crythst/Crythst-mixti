package io.mikaple.mixti;

import io.mikaple.mixti.test.mixins.GreeterMixins;
import io.mikaple.mixti.test.targets.Greeter;
import io.mikaple.mixti.test.targets.UniqueTarget;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MixtiRuntimeTest {
    @Test
    void preLoadTargetIsTransformedBeforeFirstUse() throws Exception {
        // A fresh child-first loader gives us a target class that has not been
        // loaded yet, so this exercises the ClassFileTransformer load-time path.
        try (IsolatedLoader loader = new IsolatedLoader()) {
            MixtiRuntime.register(loader, "io.mikaple.mixti.test.mixins.PreLoadMixin");

            Class<?> target = Class.forName("io.mikaple.mixti.test.targets.PreLoadTarget", true, loader);
            Object instance = target.getConstructor().newInstance();
            Method hello = target.getMethod("hello", int.class);
            assertEquals(42, hello.invoke(instance, 2));
            assertEquals(105, hello.invoke(instance, 5));
        }
    }

    private static final class IsolatedLoader extends ClassLoader implements AutoCloseable {
        IsolatedLoader() {
            super(MixtiRuntimeTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("io.mikaple.mixti.test.")) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    byte[] bytes = readBytes(name);
                    loaded = defineClass(name, bytes, 0, bytes.length);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }

        private byte[] readBytes(String name) throws ClassNotFoundException {
            String resource = name.replace('.', '/') + ".class";
            try (InputStream in = getParent().getResourceAsStream(resource)) {
                if (in == null) {
                    throw new ClassNotFoundException(name);
                }
                return in.readAllBytes();
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }

        @Override
        public void close() {
        }
    }

    @Test
    void appliesMixinsToAlreadyLoadedTargetAndSupportsAllBasicOperations() {
        // Force Greeter to be loaded BEFORE any mixin is registered.
        Greeter greeter = new Greeter();
        assertEquals(4, greeter.add(1, 3));

        MixtiRuntime.register(GreeterMixins.AddHeadMixin.class);
        MixtiRuntime.register(GreeterMixins.AddReturnMixin.class);
        assertEquals(70, greeter.add(3, 4));
        assertEquals(0, greeter.add(-1, 5));

        MixtiRuntime.register(GreeterMixins.ShadowFieldMixin.class);
        assertEquals(1, greeter.getCount());
        greeter.bump(2);
        assertEquals(103, greeter.getCount());
        assertEquals(109, greeter.compute(5));

        MixtiRuntime.register(GreeterMixins.ShadowMethodMixin.class);
        assertEquals(9, greeter.callHelper(3));

        MixtiRuntime.register(GreeterMixins.RedirectMixin.class);
        assertEquals("N=3:abc", greeter.greet("abc"));

        MixtiRuntime.register(GreeterMixins.OverwriteMixin.class);
        assertEquals(300, greeter.overwriteMe(3));

        MixtiRuntime.register(GreeterMixins.StaticInjectMixin.class);
        assertEquals(5, Greeter.staticAdd(2, 3));
        assertEquals(5, Greeter.getStaticCounter());
    }

    @Test
    void mixinPrivateFieldsUsePerInstanceSideStorage() {
        UniqueTarget a = new UniqueTarget();
        UniqueTarget b = new UniqueTarget();
        assertEquals(-1, a.read());

        MixtiRuntime.register(GreeterMixins.UniqueTargetMixin.class);
        assertEquals(3, a.read());
        assertEquals(3, b.read());
        assertEquals(6, a.read());
        assertEquals(6, b.read());
    }

    @Test
    void runtimeReportsInstrumented() {
        MixtiRuntime.register(GreeterMixins.OverwriteMixin.class);
        assertTrue(MixtiRuntime.isInstrumented());
    }
}
