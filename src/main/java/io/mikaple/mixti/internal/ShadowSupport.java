package io.mikaple.mixti.internal;

import io.mikaple.mixti.MixtiException;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import sun.misc.Unsafe;

/**
 * Runtime support used by generated mixin helper classes. This is the only
 * place that touches target class internals directly:
 *
 * <ul>
 *   <li>shadow/side fields use {@link Unsafe}, so private fields work without
 *       changing the target class schema;</li>
 *   <li>shadow methods use cached reflection / MethodHandles;</li>
 *   <li>mixin-private instance fields are stored in a weak identity side map
 *       keyed by the target instance.</li>
 * </ul>
 */
@SuppressWarnings({"removal", "deprecation"})
public final class ShadowSupport {
    private static final Unsafe UNSAFE = findUnsafe();
    private static final ConcurrentHashMap<FieldKey, ResolvedField> FIELDS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<AutoFieldKey, ResolvedField> AUTO_FIELDS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<MethodKey, Invoker> METHODS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<AutoMethodKey, Invoker> AUTO_METHODS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<SpecialKey, MethodHandle> SPECIAL_METHODS = new ConcurrentHashMap<>();

    private static final ReferenceQueue<Object> SIDE_QUEUE = new ReferenceQueue<>();
    private static final Map<WeakKey, ConcurrentHashMap<String, Object>> SIDE = new HashMap<>();

    private ShadowSupport() {
    }

    private static Unsafe findUnsafe() {
        try {
            Field field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (Unsafe) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError("Unable to obtain sun.misc.Unsafe: " + e);
        }
    }

    /**
     * Resolves a class by internal name through an anchor class's class loader.
     * Used by generated helpers when the target class is package-private and
     * cannot be referenced directly from the helper class.
     */
    public static Class<?> resolveClass(String internalName, Class<?> anchor) {
        String binaryName = internalName.replace('/', '.');
        ClassLoader loader = anchor != null ? anchor.getClassLoader() : null;
        if (loader == null) {
            loader = Thread.currentThread().getContextClassLoader();
        }
        try {
            return Class.forName(binaryName, false, loader);
        } catch (ClassNotFoundException e) {
            try {
                ClassLoader context = Thread.currentThread().getContextClassLoader();
                if (context != null && context != loader) {
                    return Class.forName(binaryName, false, context);
                }
            } catch (ClassNotFoundException ignored) {
            }
            throw new MixtiException("Unable to resolve class " + binaryName, e);
        }
    }

    /** Invokes a default (super) interface method on a target instance. */
    public static Object invokeSuperDefault(Object target, Class<?> iface, String name,
                                            String desc, Object[] args) {
        try {
            MethodType type = MethodType.fromMethodDescriptorString(desc, iface.getClassLoader());
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(iface, MethodHandles.lookup());
            MethodHandle handle = lookup.findSpecial(iface, name, type, iface).bindTo(target);
            return handle.invokeWithArguments(args);
        } catch (Throwable t) {
            if (t instanceof RuntimeException re) throw re;
            if (t instanceof Error err) throw err;
            throw new RuntimeException("Failed to invoke default interface method " + iface.getName()
                    + "." + name + desc, t);
        }
    }

    private record SpecialKey(Class<?> caller, Class<?> owner, String name, String descriptor) {
    }

    /**
     * Performs an INVOKESPECIAL-style (non-virtual) call such as {@code super.m()}
     * or a private method call. Reflection {@link Method#invoke} would dispatch
     * virtually to an override; MethodHandles.findSpecial preserves the bytecode
     * dispatch target.
     */
    public static Object invokeNonVirtual(Object target, Class<?> caller, Class<?> owner,
                                          String name, String desc, Object[] args) {
        SpecialKey key = new SpecialKey(caller, owner, name, desc);
        MethodHandle handle = SPECIAL_METHODS.get(key);
        if (handle == null) {
            try {
                MethodType type = MethodType.fromMethodDescriptorString(desc, owner.getClassLoader());
                MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(caller, MethodHandles.lookup());
                try {
                    handle = lookup.findSpecial(owner, name, type, caller);
                } catch (NoSuchMethodException | IllegalAccessException first) {
                    MethodHandles.Lookup ownerLookup = MethodHandles.privateLookupIn(owner, MethodHandles.lookup());
                    handle = ownerLookup.findSpecial(owner, name, type, owner);
                }
            } catch (Throwable t) {
                if (t instanceof RuntimeException re) throw re;
                if (t instanceof Error err) throw err;
                throw new RuntimeException("Failed to resolve non-virtual method " + owner.getName()
                        + "." + name + desc + " from " + caller.getName(), t);
            }
            MethodHandle existing = SPECIAL_METHODS.putIfAbsent(key, handle);
            if (existing != null) handle = existing;
        }
        try {
            return handle.bindTo(target).invokeWithArguments(args);
        } catch (Throwable t) {
            throw sneakyThrow(t);
        }
    }

    /** Invokes a superclass method on a target instance (helper `super.m(...)` calls). */
    public static Object invokeSuper(Object target, Class<?> owner, String name,
                                     String desc, Object[] args) {
        try {
            MethodType type = MethodType.fromMethodDescriptorString(desc, owner.getClassLoader());
            MethodHandle handle;
            try {
                MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(owner, MethodHandles.lookup());
                handle = lookup.findSpecial(owner, name, type, owner).bindTo(target);
            } catch (IllegalAccessException | NoSuchMethodException | ClassCastException first) {
                Class<?> caller = target.getClass();
                MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(caller, MethodHandles.lookup());
                handle = lookup.findSpecial(owner, name, type, caller).bindTo(target);
            }
            return handle.invokeWithArguments(args);
        } catch (Throwable t) {
            if (t instanceof RuntimeException re) throw re;
            if (t instanceof Error err) throw err;
            throw new RuntimeException("Failed to invoke superclass method " + owner.getName()
                    + "." + name + desc, t);
        }
    }

    // ------------------------------------------------------------------
    // Shadow / side fields
    // ------------------------------------------------------------------

    private record FieldKey(Class<?> owner, String name, boolean isStatic) {
    }

    private record ResolvedField(Class<?> owner, Object staticBase, long offset, Class<?> type, Field reflective) {
    }

    public static Object get(Object target, Class<?> owner, String name, boolean isStatic) {
        ResolvedField field = resolveField(owner, name, isStatic);
        if (field.reflective() != null) return readField(field, isStatic ? null : target);
        Object base = isStatic ? field.staticBase() : target;
        if (base == null) {
            throw new NullPointerException("Cannot read instance shadow field " + owner.getName() + "." + name
                    + " from null target");
        }
        Class<?> type = field.type();
        long offset = field.offset();
        if (type == boolean.class) return UNSAFE.getBoolean(base, offset);
        if (type == byte.class) return UNSAFE.getByte(base, offset);
        if (type == char.class) return UNSAFE.getChar(base, offset);
        if (type == short.class) return UNSAFE.getShort(base, offset);
        if (type == int.class) return UNSAFE.getInt(base, offset);
        if (type == long.class) return UNSAFE.getLong(base, offset);
        if (type == float.class) return UNSAFE.getFloat(base, offset);
        if (type == double.class) return UNSAFE.getDouble(base, offset);
        return UNSAFE.getObject(base, offset);
    }

    public static void set(Object target, Class<?> owner, String name, boolean isStatic, Object value) {
        ResolvedField field = resolveField(owner, name, isStatic);
        if (field.reflective() != null) { writeField(field, isStatic ? null : target, value); return; }
        Object base = isStatic ? field.staticBase() : target;
        if (base == null) {
            throw new NullPointerException("Cannot write instance shadow field " + owner.getName() + "." + name
                    + " on null target");
        }
        Class<?> type = field.type();
        long offset = field.offset();
        if (type == boolean.class) {
            UNSAFE.putBoolean(base, offset, (Boolean) value);
        } else if (type == byte.class) {
            UNSAFE.putByte(base, offset, ((Number) value).byteValue());
        } else if (type == char.class) {
            UNSAFE.putChar(base, offset, (Character) value);
        } else if (type == short.class) {
            UNSAFE.putShort(base, offset, ((Number) value).shortValue());
        } else if (type == int.class) {
            UNSAFE.putInt(base, offset, ((Number) value).intValue());
        } else if (type == long.class) {
            UNSAFE.putLong(base, offset, ((Number) value).longValue());
        } else if (type == float.class) {
            UNSAFE.putFloat(base, offset, ((Number) value).floatValue());
        } else if (type == double.class) {
            UNSAFE.putDouble(base, offset, ((Number) value).doubleValue());
        } else {
            UNSAFE.putObject(base, offset, value);
        }
    }

    public static Object getAuto(Object target, Class<?> owner, String name) {
        ResolvedField field = resolveAutoField(owner, name);
        Object base = field.staticBase() != null ? field.staticBase() : target;
        if (field.reflective() != null) return readField(field, base);
        if (base == null) {
            throw new NullPointerException("Cannot read instance field " + owner.getName() + "." + name
                    + " from null target");
        }
        return readField(field, base);
    }

    public static void setAuto(Object target, Class<?> owner, String name, Object value) {
        ResolvedField field = resolveAutoField(owner, name);
        Object base = field.staticBase() != null ? field.staticBase() : target;
        if (field.reflective() != null) { writeField(field, base, value); return; }
        if (base == null) {
            throw new NullPointerException("Cannot write instance field " + owner.getName() + "." + name
                    + " on null target");
        }
        writeField(field, base, value);
    }

    /** Dynamically invokes an instance method on the target's runtime class (virtual dispatch). */
    public static Object invokeVirtualAuto(Object target, String name, String descriptor, Object[] args) {
        if (target == null) {
            throw new NullPointerException("Cannot invoke virtual method " + name + descriptor + " on null target");
        }
        return invokeAuto(target, target.getClass(), name, descriptor, args);
    }

    /** Stack-order helper for PUTFIELD lowering: (target, value, owner, name). */
    public static void setAutoValue(Object target, Object value, Class<?> owner, String name) {
        setAuto(target, owner, name, value);
    }

    /** Stack-order helper for PUTSTATIC lowering: (value, owner, name). */
    public static void setAutoStatic(Object value, Class<?> owner, String name) {
        setAuto(null, owner, name, value);
    }

    /** Stack-order helper for GETSTATIC lowering: (owner, name). */
    public static Object getAutoStatic(Class<?> owner, String name) {
        return getAuto(null, owner, name);
    }

    private record AutoFieldKey(Class<?> owner, String name) {
    }

    private static ResolvedField resolveAutoField(Class<?> owner, String name) {
        AutoFieldKey key = new AutoFieldKey(owner, name);
        ResolvedField cached = AUTO_FIELDS.get(key);
        if (cached != null) {
            return cached;
        }
        Field field = findFieldAuto(owner, name);
        if (field == null) {
            throw new MixtiException("Accessor field " + owner.getName() + "." + name + " does not exist");
        }
        try {
            boolean isStatic = Modifier.isStatic(field.getModifiers());
            ResolvedField resolved;
            if (isStatic) {
                try {
                    Object base = UNSAFE.staticFieldBase(field);
                    long offset = UNSAFE.staticFieldOffset(field);
                    resolved = new ResolvedField(owner, base, offset, field.getType(), null);
                } catch (RuntimeException unsupported) {
                    field.setAccessible(true);
                    resolved = new ResolvedField(owner, null, 0L, field.getType(), field);
                }
            } else {
                try {
                    long offset = UNSAFE.objectFieldOffset(field);
                    resolved = new ResolvedField(owner, null, offset, field.getType(), null);
                } catch (RuntimeException unsupported) {
                    if (!field.trySetAccessible()) throw unsupported;
                    resolved = new ResolvedField(owner, null, 0L, field.getType(), field);
                }
            }
            AUTO_FIELDS.putIfAbsent(key, resolved);
            return resolved;
        } catch (RuntimeException e) {
            throw new MixtiException("Unable to access accessor field " + owner.getName() + "." + name, e);
        }
    }

    private static Field findFieldAuto(Class<?> owner, String name) {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        for (Class<?> iface : collectInterfaces(owner)) {
            try {
                return iface.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static Object readField(ResolvedField field, Object base) {
        Field reflective = field.reflective();
        if (reflective != null) {
            try {
                Object receiver = Modifier.isStatic(reflective.getModifiers()) ? null : base;
                return reflective.get(receiver);
            } catch (IllegalAccessException | IllegalArgumentException e) {
                throw new MixtiException("Unable to read field " + field.owner().getName(), e);
            }
        }
        Class<?> type = field.type();
        long offset = field.offset();
        if (type == boolean.class) return UNSAFE.getBoolean(base, offset);
        if (type == byte.class) return UNSAFE.getByte(base, offset);
        if (type == char.class) return UNSAFE.getChar(base, offset);
        if (type == short.class) return UNSAFE.getShort(base, offset);
        if (type == int.class) return UNSAFE.getInt(base, offset);
        if (type == long.class) return UNSAFE.getLong(base, offset);
        if (type == float.class) return UNSAFE.getFloat(base, offset);
        if (type == double.class) return UNSAFE.getDouble(base, offset);
        return UNSAFE.getObject(base, offset);
    }

    private static void writeField(ResolvedField field, Object base, Object value) {
        Field reflective = field.reflective();
        if (reflective != null) {
            try {
                Object receiver = Modifier.isStatic(reflective.getModifiers()) ? null : base;
                reflective.set(receiver, value);
                return;
            } catch (IllegalAccessException | IllegalArgumentException e) {
                throw new MixtiException("Unable to write field " + field.owner().getName(), e);
            }
        }
        Class<?> type = field.type();
        long offset = field.offset();
        if (type == boolean.class) {
            UNSAFE.putBoolean(base, offset, (Boolean) value);
        } else if (type == byte.class) {
            UNSAFE.putByte(base, offset, ((Number) value).byteValue());
        } else if (type == char.class) {
            UNSAFE.putChar(base, offset, (Character) value);
        } else if (type == short.class) {
            UNSAFE.putShort(base, offset, ((Number) value).shortValue());
        } else if (type == int.class) {
            UNSAFE.putInt(base, offset, ((Number) value).intValue());
        } else if (type == long.class) {
            UNSAFE.putLong(base, offset, ((Number) value).longValue());
        } else if (type == float.class) {
            UNSAFE.putFloat(base, offset, ((Number) value).floatValue());
        } else if (type == double.class) {
            UNSAFE.putDouble(base, offset, ((Number) value).doubleValue());
        } else {
            UNSAFE.putObject(base, offset, value);
        }
    }

    public static Object invokeAuto(Object target, Class<?> owner, String name, String descriptor,
                                    Object[] args) {
        AutoMethodKey key = new AutoMethodKey(owner, name, descriptor);
        Invoker invoker = AUTO_METHODS.get(key);
        if (invoker == null) {
            if ("<init>".equals(name)) {
                Constructor<?> ctor = findConstructor(owner, descriptor);
                if (ctor == null) {
                    throw new MixtiException("Invoker constructor " + owner.getName() + descriptor
                            + " does not exist");
                }
                invoker = makeConstructorInvoker(owner, ctor);
            } else {
                Method method = findMethodAny(owner, name, descriptor);
                if (method == null) {
                    throw new MixtiException("Invoker method " + owner.getName() + "." + name + descriptor
                            + " does not exist");
                }
                invoker = makeInvoker(owner, method);
            }
            AUTO_METHODS.putIfAbsent(key, invoker);
        }
        return invokeInvoker(invoker, target, args);
    }

    private static Constructor<?> findConstructor(Class<?> owner, String descriptor) {
        MethodType mt = MethodType.fromMethodDescriptorString(descriptor, owner.getClassLoader());
        try {
            return owner.getDeclaredConstructor(mt.parameterArray());
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static Invoker makeConstructorInvoker(Class<?> owner, Constructor<?> ctor) {
        boolean accessible;
        try {
            accessible = ctor.trySetAccessible();
        } catch (RuntimeException e) {
            accessible = false;
        }
        if (accessible) {
            return new Invoker(null, ctor, null, false);
        }
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(owner, MethodHandles.lookup());
            MethodType ctorType = MethodType.methodType(void.class, ctor.getParameterTypes());
            MethodHandle handle = lookup.findConstructor(owner, ctorType);
            return new Invoker(null, ctor, handle, false);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new MixtiException("Constructor " + owner.getName() + " is not accessible", e);
        }
    }

    private record AutoMethodKey(Class<?> owner, String name, String descriptor) {
    }

    private static Method findMethodAny(Class<?> owner, String name, String descriptor) {
        MethodType mt = MethodType.fromMethodDescriptorString(descriptor, owner.getClassLoader());
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, mt.parameterArray());
            } catch (NoSuchMethodException ignored) {
            }
        }
        for (Class<?> iface : collectInterfaces(owner)) {
            try {
                return iface.getDeclaredMethod(name, mt.parameterArray());
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static ResolvedField resolveField(Class<?> owner, String name, boolean isStatic) {
        FieldKey key = new FieldKey(owner, name, isStatic);
        ResolvedField cached = FIELDS.get(key);
        if (cached != null) {
            return cached;
        }
        Field field = findField(owner, name, isStatic);
        if (field == null) {
            throw new MixtiException("Shadow field " + owner.getName() + "." + name + " does not exist");
        }
        if (Modifier.isStatic(field.getModifiers()) != isStatic) {
            throw new MixtiException("Shadow field " + owner.getName() + "." + name
                    + " static mismatch (expected static=" + isStatic + ")");
        }
        try {
            ResolvedField resolved;
            if (isStatic) {
                try {
                    Object base = UNSAFE.staticFieldBase(field);
                    long offset = UNSAFE.staticFieldOffset(field);
                    resolved = new ResolvedField(owner, base, offset, field.getType(), null);
                } catch (RuntimeException unsupported) {
                    field.setAccessible(true);
                    resolved = new ResolvedField(owner, null, 0L, field.getType(), field);
                }
            } else {
                try {
                    long offset = UNSAFE.objectFieldOffset(field);
                    resolved = new ResolvedField(owner, null, offset, field.getType(), null);
                } catch (RuntimeException unsupported) {
                    if (!field.trySetAccessible()) throw unsupported;
                    resolved = new ResolvedField(owner, null, 0L, field.getType(), field);
                }
            }
            FIELDS.putIfAbsent(key, resolved);
            return resolved;
        } catch (RuntimeException e) {
            // Some JVMs require accessibility before exposing an offset. Records
            // reject Unsafe offsets entirely, so fall back to reflection too.
            try {
                if (!field.trySetAccessible()) throw e;
                ResolvedField resolved;
                if (isStatic) {
                    resolved = new ResolvedField(owner, null, 0L, field.getType(), field);
                } else {
                    long offset = UNSAFE.objectFieldOffset(field);
                    resolved = new ResolvedField(owner, null, offset, field.getType(), null);
                }
                FIELDS.putIfAbsent(key, resolved);
                return resolved;
            } catch (RuntimeException ignored) {
                throw new MixtiException("Unable to access shadow field " + owner.getName() + "." + name, e);
            }
        }
    }

    private static Field findField(Class<?> owner, String name, boolean isStatic) {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                if (Modifier.isStatic(f.getModifiers()) == isStatic) {
                    return f;
                }
            } catch (NoSuchFieldException ignored) {
            }
        }
        if (isStatic) {
            for (Class<?> iface : collectInterfaces(owner)) {
                try {
                    Field f = iface.getDeclaredField(name);
                    if (Modifier.isStatic(f.getModifiers())) {
                        return f;
                    }
                } catch (NoSuchFieldException ignored) {
                }
            }
        }
        return null;
    }

    public static Object getSide(Object target, String mixin, String field) {
        if (target == null) {
            throw new NullPointerException("Cannot read mixin field " + mixin + "." + field + " on null target");
        }
        String key = sideKey(mixin, field);
        ConcurrentHashMap<String, Object> map;
        synchronized (SIDE) {
            expungeSide();
            map = SIDE.get(new WeakKey(target));
        }
        return map == null ? null : map.get(key);
    }

    /** Stack-order helper for PUTFIELD lowering on mixin side fields. */
    public static void setSideValue(Object target, Object value, String mixin, String field) {
        setSide(target, mixin, field, value);
    }

    public static void setSide(Object target, String mixin, String field, Object value) {
        if (target == null) {
            throw new NullPointerException("Cannot write mixin field " + mixin + "." + field + " on null target");
        }
        String key = sideKey(mixin, field);
        ConcurrentHashMap<String, Object> map;
        synchronized (SIDE) {
            expungeSide();
            WeakKey lookup = new WeakKey(target);
            map = SIDE.get(lookup);
            if (map == null) {
                if (value == null && !hasSide(target, mixin, field)) {
                    return;
                }
                map = new ConcurrentHashMap<>();
                SIDE.put(lookup, map);
            }
        }
        if (value == null) {
            map.remove(key);
        } else {
            map.put(key, value);
        }
    }

    private static boolean hasSide(Object target, String mixin, String field) {
        ConcurrentHashMap<String, Object> map = SIDE.get(new WeakKey(target));
        return map != null && map.containsKey(sideKey(mixin, field));
    }

    private static String sideKey(String mixin, String field) {
        return mixin + "#" + field;
    }

    private static void expungeSide() {
        Object ref;
        while ((ref = SIDE_QUEUE.poll()) != null) {
            SIDE.remove(ref);
        }
    }

    private static final class WeakKey extends WeakReference<Object> {
        private final int hash;

        WeakKey(Object referent) {
            super(referent, SIDE_QUEUE);
            this.hash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof WeakKey other)) {
                return false;
            }
            Object a = get();
            return a != null && a == other.get();
        }
    }

    // ------------------------------------------------------------------
    // Shadow methods
    // ------------------------------------------------------------------

    private record MethodKey(Class<?> owner, String name, String descriptor, boolean isStatic) {
    }

    private record Invoker(Method method, Constructor<?> constructor, MethodHandle handle, boolean isStatic) {
    }

    public static Object invoke(Object target, Class<?> owner, String name, String descriptor,
                                boolean isStatic, Object[] args) {
        Invoker invoker = resolveInvoker(owner, name, descriptor, isStatic);
        return invokeInvoker(invoker, target, args);
    }

    private static Invoker resolveInvoker(Class<?> owner, String name, String descriptor, boolean isStatic) {
        MethodKey key = new MethodKey(owner, name, descriptor, isStatic);
        Invoker cached = METHODS.get(key);
        if (cached != null) {
            return cached;
        }
        Method method = findMethod(owner, name, descriptor, isStatic);
        if (method == null) {
            throw new MixtiException("Shadow method " + owner.getName() + "." + name + descriptor
                    + " does not exist");
        }
        Invoker invoker = makeInvoker(owner, method);
        METHODS.putIfAbsent(key, invoker);
        return invoker;
    }

    private static Invoker makeInvoker(Class<?> owner, Method method) {
        boolean isStatic = Modifier.isStatic(method.getModifiers());
        boolean accessible;
        try {
            accessible = method.trySetAccessible();
        } catch (RuntimeException e) {
            accessible = false;
        }
        if (accessible) {
            return new Invoker(method, null, null, isStatic);
        }
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(owner, MethodHandles.lookup());
            MethodHandle handle = lookup.unreflect(method);
            return new Invoker(method, null, handle, isStatic);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new MixtiException("Method " + owner.getName() + "." + method.getName()
                    + " is not accessible", e);
        }
    }

    private static Object invokeInvoker(Invoker invoker, Object target, Object[] args) {
        try {
            if (invoker.constructor() != null) {
                if (invoker.handle() != null) {
                    return invoker.handle().invokeWithArguments(args);
                }
                return invoker.constructor().newInstance(args);
            }
            if (invoker.handle() != null) {
                if (invoker.isStatic()) {
                    return invoker.handle().invokeWithArguments(args);
                }
                Object[] all = new Object[args.length + 1];
                all[0] = target;
                System.arraycopy(args, 0, all, 1, args.length);
                return invoker.handle().invokeWithArguments(all);
            }
            return invoker.method().invoke(invoker.isStatic() ? null : target, args);
        } catch (InvocationTargetException e) {
            throw sneakyThrow(e.getCause());
        } catch (Throwable t) {
            throw sneakyThrow(t);
        }
    }

    private static Method findMethod(Class<?> owner, String name, String descriptor, boolean isStatic) {
        MethodType mt = MethodType.fromMethodDescriptorString(descriptor, owner.getClassLoader());
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, mt.parameterArray());
                if (Modifier.isStatic(m.getModifiers()) == isStatic) {
                    return m;
                }
            } catch (NoSuchMethodException ignored) {
            }
        }
        for (Class<?> iface : collectInterfaces(owner)) {
            try {
                Method m = iface.getDeclaredMethod(name, mt.parameterArray());
                if (Modifier.isStatic(m.getModifiers()) == isStatic) {
                    return m;
                }
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static List<Class<?>> collectInterfaces(Class<?> owner) {
        List<Class<?>> result = new ArrayList<>();
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            for (Class<?> iface : c.getInterfaces()) {
                addInterface(result, iface);
            }
        }
        return result;
    }

    private static void addInterface(List<Class<?>> result, Class<?> iface) {
        if (result.contains(iface)) {
            return;
        }
        result.add(iface);
        for (Class<?> parent : iface.getInterfaces()) {
            addInterface(result, parent);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneakyThrow(Throwable t) throws T {
        throw (T) t;
    }
}
