package io.mikaple.mixti.internal;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import java.util.Arrays;

/**
 * Runtime support for original MixinExtras {@link Operation} calls. The
 * returned objects use the original MixinExtras interface directly.
 */
public final class WrapOperationSupport {
    private WrapOperationSupport() {
    }

    /**
     * Creates an Operation for an invocation whose operands are supplied in
     * {@code Operation.call(...)} (including the receiver for non-static
     * invocations, matching MixinExtras semantics).
     */
    public static Operation<Object> create(Class<?> owner, String name, String desc, boolean isStatic) {
        return new MethodOperation(owner, name, desc, isStatic);
    }

    /**
     * Creates an Operation for @WrapMethod, where the receiver is implicitly
     * the target object captured at wrapper creation time.
     */
    public static Operation<Object> createBound(Object target, Class<?> owner, String name,
                                                String desc, boolean isStatic) {
        return new BoundOperation(target, owner, name, desc, isStatic);
    }

    private static final class MethodOperation implements Operation<Object> {
        private final Class<?> owner;
        private final String name;
        private final String desc;
        private final boolean isStatic;

        MethodOperation(Class<?> owner, String name, String desc, boolean isStatic) {
            this.owner = owner;
            this.name = name;
            this.desc = desc;
            this.isStatic = isStatic;
        }

        @Override
        public Object call(Object... args) {
            if (isStatic) {
                return ShadowSupport.invoke(null, owner, name, desc, true, args);
            }
            if (args.length == 0) {
                throw new IllegalArgumentException("Missing receiver for call to " + owner.getName()
                        + "." + name + desc);
            }
            Object receiver = args[0];
            Object[] callArgs = Arrays.copyOfRange(args, 1, args.length);
            return ShadowSupport.invoke(receiver, owner, name, desc, false, callArgs);
        }
    }

    private static final class BoundOperation implements Operation<Object> {
        private final Object target;
        private final Class<?> owner;
        private final String name;
        private final String desc;
        private final boolean isStatic;

        BoundOperation(Object target, Class<?> owner, String name, String desc, boolean isStatic) {
            this.target = target;
            this.owner = owner;
            this.name = name;
            this.desc = desc;
            this.isStatic = isStatic;
        }

        @Override
        public Object call(Object... args) {
            return ShadowSupport.invoke(isStatic ? null : target, owner, name, desc, isStatic, args);
        }
    }
}
