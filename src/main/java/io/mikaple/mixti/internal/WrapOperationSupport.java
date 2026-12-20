package io.mikaple.mixti.internal;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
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
        return new MethodOperation(owner, name, desc, isStatic, false, null);
    }

    /**
     * Creates an Operation preserving INVOKESPECIAL (non-virtual) dispatch, such as
     * {@code super.m()} calls whose target method is overridden by the receiver class.
     */
    public static Operation<Object> create(Class<?> owner, String name, String desc,
                                            boolean isStatic, boolean special, Class<?> caller) {
        return new MethodOperation(owner, name, desc, isStatic, special, caller);
    }

    /**
     * Creates an Operation for @WrapMethod, where the receiver is implicitly
     * the target object captured at wrapper creation time.
     */
    public static Operation<Object> createBound(Object target, Class<?> owner, String name,
                                                String desc, boolean isStatic) {
        return new BoundOperation(target, owner, name, desc, isStatic);
    }

    /**
     * Builds a nested Operation chain. When the returned Operation is called,
     * the handler on {@code helperClass} is invoked with the call arguments
     * (preceded by the target object for instance mixin handlers) and {@code next}
     * as its Operation parameter.
     */
    public static Operation<Object> chain(Operation<Object> next, Object target, Class<?> helperClass,
                                          String methodName, String methodDesc, boolean needsTarget) {
        MethodHandle handle;
        try {
            handle = MethodHandles.publicLookup().findStatic(helperClass, methodName,
                    MethodType.fromMethodDescriptorString(methodDesc, helperClass.getClassLoader()));
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new IllegalStateException("Unable to link chained @WrapOperation helper "
                    + helperClass.getName() + "." + methodName + methodDesc, e);
        }
        return new ChainOperation(next, target, handle, needsTarget);
    }

    /**
     * Builds a nested Operation chain where inner handlers may capture fixed
     * values (for example {@code @Local} parameters) at the injection point.
     * Each layout entry maps a helper parameter: -1 target, -2 next operation,
     * >=0 call argument index, <=-100 captured value index (-code-100).
     */
    public static Operation<Object> chainWithPlan(Operation<Object> next, Object target, Class<?> helperClass,
                                                  String methodName, String methodDesc,
                                                  int[] layout, Object[] captures) {
        MethodHandle handle;
        try {
            handle = MethodHandles.publicLookup().findStatic(helperClass, methodName,
                    MethodType.fromMethodDescriptorString(methodDesc, helperClass.getClassLoader()));
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new IllegalStateException("Unable to link chained @WrapOperation helper "
                    + helperClass.getName() + "." + methodName + methodDesc, e);
        }
        return new PlanChainOperation(next, target, handle, layout, captures);
    }

    /** Creates an Operation backed by a generated mixin helper method. */
    public static Operation<Object> fromHelper(Object target, Class<?> helperClass,
                                               String methodName, String methodDesc, boolean needsTarget) {
        try {
            MethodHandle handle = MethodHandles.publicLookup().findStatic(helperClass, methodName,
                    MethodType.fromMethodDescriptorString(methodDesc, helperClass.getClassLoader()));
            return new HelperOperation(target, handle, needsTarget);
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new IllegalStateException("Unable to link helper operation "
                    + helperClass.getName() + "." + methodName + methodDesc, e);
        }
    }

    /** Creates an Operation returning a previously evaluated expression value. */
    public static Operation<Object> capture(Object value) {
        return new ValueOperation(value);
    }

    /** Creates an Operation that constructs a new instance of the given class/constructor. */
    public static Operation<Object> createConstructor(Class<?> owner, String constructorDesc) {
        return new ConstructorOperation(owner, constructorDesc);
    }

    /** Creates an Operation for wrapping GETFIELD/GETSTATIC/PUTFIELD/PUTSTATIC. */
    public static Operation<Object> createField(Class<?> owner, String name, String desc, int opcode) {
        return new FieldOperation(owner, name, desc, opcode);
    }

    private static final class ValueOperation implements Operation<Object> {
        private final Object value;

        ValueOperation(Object value) {
            this.value = value;
        }

        @Override
        public Object call(Object... args) {
            return value;
        }
    }

    private static final class ConstructorOperation implements Operation<Object> {
        private final Class<?> owner;
        private final String desc;
        private volatile Constructor<?> constructor;

        ConstructorOperation(Class<?> owner, String desc) {
            this.owner = owner;
            this.desc = desc;
        }

        @Override
        public Object call(Object... args) {
            try {
                Constructor<?> ctor = constructor;
                if (ctor == null) {
                    Class<?>[] parameterTypes = MethodType
                            .fromMethodDescriptorString(desc, owner.getClassLoader())
                            .parameterArray();
                    ctor = owner.getDeclaredConstructor(parameterTypes);
                    ctor.setAccessible(true);
                    constructor = ctor;
                }
                return ctor.newInstance(args);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) throw re;
                if (cause instanceof Error err) throw err;
                throw new RuntimeException(cause);
            } catch (ReflectiveOperationException | LinkageError e) {
                throw new IllegalStateException("Unable to invoke constructor " + owner.getName() + desc, e);
            }
        }
    }

    private static final class FieldOperation implements Operation<Object> {
        private final Class<?> owner;
        private final String name;
        private final String desc;
        private final int opcode;

        FieldOperation(Class<?> owner, String name, String desc, int opcode) {
            this.owner = owner;
            this.name = name;
            this.desc = desc;
            this.opcode = opcode;
        }

        @Override
        public Object call(Object... args) {
            switch (opcode) {
                case org.objectweb.asm.Opcodes.GETSTATIC:
                    return ShadowSupport.getAuto(null, owner, name);
                case org.objectweb.asm.Opcodes.PUTSTATIC:
                    ShadowSupport.setAuto(null, owner, name, args.length > 0 ? args[0] : null);
                    return null;
                case org.objectweb.asm.Opcodes.GETFIELD:
                    return ShadowSupport.getAuto(args[0], owner, name);
                case org.objectweb.asm.Opcodes.PUTFIELD:
                    ShadowSupport.setAuto(args[0], owner, name, args[1]);
                    return null;
                default:
                    throw new IllegalStateException("Unsupported field operation " + opcode);
            }
        }
    }

    private static final class HelperOperation implements Operation<Object> {
        private final Object target;
        private final MethodHandle handle;
        private final boolean needsTarget;

        HelperOperation(Object target, MethodHandle handle, boolean needsTarget) {
            this.target = target;
            this.handle = handle;
            this.needsTarget = needsTarget;
        }

        @Override
        public Object call(Object... args) {
            Object[] all = new Object[args.length + (needsTarget ? 1 : 0)];
            int i = 0;
            if (needsTarget) {
                all[i++] = target;
            }
            for (Object arg : args) {
                all[i++] = arg;
            }
            try {
                return handle.invokeWithArguments(all);
            } catch (Throwable t) {
                if (t instanceof RuntimeException re) throw re;
                if (t instanceof Error err) throw err;
                throw new RuntimeException(t);
            }
        }
    }

    private static final class ChainOperation implements Operation<Object> {
        private final Operation<Object> next;
        private final Object target;
        private final MethodHandle handle;
        private final boolean needsTarget;

        ChainOperation(Operation<Object> next, Object target, MethodHandle handle, boolean needsTarget) {
            this.next = next;
            this.target = target;
            this.handle = handle;
            this.needsTarget = needsTarget;
        }

        @Override
        public Object call(Object... args) {
            Object[] all = new Object[args.length + (needsTarget ? 1 : 0) + 1];
            int i = 0;
            if (needsTarget) {
                all[i++] = target;
            }
            for (Object arg : args) {
                all[i++] = arg;
            }
            all[i] = next;
            try {
                return handle.invokeWithArguments(all);
            } catch (Throwable t) {
                if (t instanceof RuntimeException re) throw re;
                if (t instanceof Error err) throw err;
                throw new RuntimeException(t);
            }
        }
    }

    private static final class PlanChainOperation implements Operation<Object> {
        private final Operation<Object> next;
        private final Object target;
        private final MethodHandle handle;
        private final int[] layout;
        private final Object[] captures;

        PlanChainOperation(Operation<Object> next, Object target, MethodHandle handle,
                           int[] layout, Object[] captures) {
            this.next = next;
            this.target = target;
            this.handle = handle;
            this.layout = layout;
            this.captures = captures;
        }

        @Override
        public Object call(Object... args) {
            Object[] all = new Object[layout.length];
            for (int i = 0; i < layout.length; i++) {
                int code = layout[i];
                if (code == -1) {
                    all[i] = target;
                } else if (code == -2) {
                    all[i] = next;
                } else if (code >= 0) {
                    all[i] = args[code];
                } else {
                    all[i] = captures[-code - 100];
                }
            }
            try {
                return handle.invokeWithArguments(all);
            } catch (Throwable t) {
                if (t instanceof RuntimeException re) throw re;
                if (t instanceof Error err) throw err;
                throw new RuntimeException(t);
            }
        }
    }

    private static final class MethodOperation implements Operation<Object> {
        private final Class<?> owner;
        private final String name;
        private final String desc;
        private final boolean isStatic;
        private final boolean special;
        private final Class<?> caller;

        MethodOperation(Class<?> owner, String name, String desc, boolean isStatic,
                        boolean special, Class<?> caller) {
            this.owner = owner;
            this.name = name;
            this.desc = desc;
            this.isStatic = isStatic;
            this.special = special;
            this.caller = caller;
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
            if (special) {
                return ShadowSupport.invokeNonVirtual(receiver, caller, owner, name, desc, callArgs);
            }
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
