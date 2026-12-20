package io.mikaple.mixti.shadow.loaded;

import io.mikaple.mixti.MixtiException;
import io.mikaple.mixti.MixtiRuntime;
import io.mikaple.mixti.agent.MixtiAgent;
import io.mikaple.mixti.internal.HelperGenerator;
import io.mikaple.mixti.internal.MixinDefinition;
import io.mikaple.mixti.internal.MixinParser;
import io.mikaple.mixti.internal.MixinPlan;

import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Explicit opt-in API for klass-swap schema handling of ALREADY LOADED target
 * classes. It is deliberately not wired into the default MixtiRuntime.register
 * path; callers must invoke prepare(...) and then explicitly batch-swap.
 *
 * <p>All mixins for one target must be passed in the same prepare batch; the
 * batch first merges all SchemaOps members and generates exactly one
 * {@code T$$Mixti extends T} shadow class per target (no instance fields).</p>
 */
public final class LoadedSchemaRuntime {
    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final Map<Class<?>, String> PREPARED =
            Collections.synchronizedMap(new WeakHashMap<>());

    private LoadedSchemaRuntime() {
    }

    private record GroupKey(ClassLoader loader, String targetInternal) {
    }

    private record ParsedMixin(Class<?> mixinClass, MixinDefinition definition, String targetInternal) {
    }

    private static final class Group {
        final GroupKey key;
        final List<ParsedMixin> mixins = new ArrayList<>();

        Group(GroupKey key) {
            this.key = key;
        }
    }

    private record PreparedTemp(Group group, Class<?> targetClass, byte[] targetBytes) {
    }

    private record DefinedTarget(PreparedTemp temp, List<MixinPlan> plans,
                                 ShadowSchemaGenerator.Result schema, Class<?> shadowClass) {
    }

    public static LoadedSchemaSession prepare(Class<?>... mixinClasses) {
        if (mixinClasses == null || mixinClasses.length == 0) {
            throw new IllegalArgumentException("at least one mixin class is required");
        }
        Instrumentation inst = ensureInstrumentation();
        Map<GroupKey, Group> groups = new LinkedHashMap<>();
        for (Class<?> mixinClass : mixinClasses) {
            if (mixinClass == null) throw new IllegalArgumentException("mixinClass == null");
            ClassLoader loader = mixinClass.getClassLoader();
            String internal = mixinClass.getName().replace('.', '/');
            byte[] bytes = LoadedClassBytes.read(loader, internal);
            if (bytes == null) {
                throw new MixtiException("Mixin class bytes not found: " + internal);
            }
            MixinDefinition def = MixinParser.parse(internal, bytes);
            for (String targetInternal : def.targets) {
                GroupKey key = new GroupKey(loader, targetInternal);
                Group group = groups.computeIfAbsent(key, Group::new);
                group.mixins.add(new ParsedMixin(mixinClass, def, targetInternal));
            }
        }
        // Validate all targets before defining any class.
        List<PreparedTemp> temps = new ArrayList<>();
        for (Group group : groups.values()) {
            Class<?> targetClass = findLoadedTarget(inst, group.key.loader, group.key.targetInternal);
            if (targetClass == null) {
                throw new MixtiException("LoadedSchemaRuntime requires target class already loaded: "
                        + group.key.targetInternal.replace('/', '.'));
            }
            validateTarget(targetClass, group);
            byte[] targetBytes = LoadedClassBytes.read(targetClass);
            if (targetBytes == null) {
                throw new MixtiException("Target class bytes not found for " + targetClass.getName());
            }
            temps.add(new PreparedTemp(group, targetClass, targetBytes));
        }
        // Define helpers and generate one merged shadow class per target.
        List<DefinedTarget> defined = new ArrayList<>();
        for (PreparedTemp temp : temps) {
            Class<?> targetClass = temp.targetClass;
            String targetInternal = temp.group.key.targetInternal;
            List<MixinPlan> plans = new ArrayList<>();
            for (ParsedMixin parsed : temp.group.mixins) {
                long sequence = SEQUENCE.incrementAndGet();
                String helperInternal = parsed.definition.mixinInternalName + "$Mixti$loaded$" + sequence;
                byte[] helperBytes;
                try {
                    helperBytes = HelperGenerator.generate(parsed.definition, targetInternal,
                            helperInternal, parsed.mixinClass.getClassLoader(), true);
                } catch (RuntimeException e) {
                    throw new MixtiException("Failed to generate loaded-schema helper for "
                            + parsed.definition.mixinInternalName.replace('/', '.') + " -> "
                            + targetInternal.replace('/', '.'), e);
                }
                try {
                    MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(
                            parsed.mixinClass, MethodHandles.lookup());
                    lookup.defineClass(helperBytes);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    throw new MixtiException("Failed to define loaded-schema helper class " + helperInternal, e);
                }
                plans.add(new MixinPlan(parsed.definition, helperInternal, targetInternal,
                        parsed.definition.priority, sequence, "loaded-schema:" + targetInternal));
            }
            ShadowSchemaGenerator.Result schema = ShadowSchemaGenerator.generate(
                    targetInternal, temp.targetBytes, plans, targetClass.getClassLoader());
            String shadowName = schema.internalName().replace('/', '.');
            Class<?> shadowClass;
            try {
                MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(targetClass, MethodHandles.lookup());
                shadowClass = lookup.defineClass(schema.bytes());
            } catch (ReflectiveOperationException | RuntimeException e) {
                throw new MixtiException("Failed to define shadow class " + shadowName + " for "
                        + targetClass.getName(), e);
            }
            if (!shadowClass.getName().equals(shadowName) || shadowClass.getSuperclass() != targetClass) {
                throw new MixtiException("Generated shadow class mismatch: " + shadowClass.getName());
            }
            if (shadowClass.getDeclaredFields().length != 0) {
                throw new MixtiException("Shadow class " + shadowName + " must not declare instance fields");
            }
            Object targetSample = KlassSwapEngine.allocateSample(targetClass);
            Object shadowSample = KlassSwapEngine.allocateSample(shadowClass);
            long targetSize = inst.getObjectSize(targetSample);
            long shadowSize = inst.getObjectSize(shadowSample);
            if (targetSize != shadowSize) {
                throw new MixtiException("Klass-swap shadow size mismatch for " + targetClass.getName()
                        + ": " + targetSize + " vs " + shadowSize);
            }
            defined.add(new DefinedTarget(temp, List.copyOf(plans), schema, shadowClass));
        }
        LoadedSchemaTransformer transformer = LoadedSchemaTransformer.install(inst);
        for (DefinedTarget d : defined) {
            transformer.registerTargetPlans(d.temp.group.key.targetInternal, d.plans);
        }
        List<Class<?>> targetsToRetransform = new ArrayList<>();
        for (DefinedTarget d : defined) {
            if (!inst.isModifiableClass(d.temp.targetClass)) {
                throw new MixtiException("Target class is not modifiable: " + d.temp.targetClass.getName());
            }
            targetsToRetransform.add(d.temp.targetClass);
        }
        LoadedSchemaTransformer.retransform(inst, transformer,
                targetsToRetransform.toArray(new Class<?>[0]));
        for (DefinedTarget d : defined) {
            transformer.registerNewPointRule(d.temp.group.key.targetInternal,
                    d.schema.internalName(), d.schema.constructorDescs());
            PREPARED.put(d.temp.targetClass, d.schema.internalName());
        }
        Map<Class<?>, LoadedSchemaSession.PreparedTarget> prepared = new LinkedHashMap<>();
        for (DefinedTarget d : defined) {
            KlassSwapEngine engine = KlassSwapEngine.create();
            prepared.put(d.temp.targetClass, new LoadedSchemaSession.PreparedTarget(
                    d.temp.targetClass, d.shadowClass, d.temp.group.key.targetInternal,
                    d.schema.internalName(), d.plans, d.schema.constructorDescs(), engine));
        }
        List<GetClassUsageScanner.Warning> warnings = new ArrayList<>();
        for (DefinedTarget d : defined) {
            warnings.addAll(GetClassUsageScanner.scanLoaded(inst, d.temp.targetClass, true));
        }
        LoadedSchemaSession session = new LoadedSchemaSession(inst, transformer,
                prepared, warnings);
        session.rewriteNewPoints();
        return session;
    }

    public static LoadedSchemaSession prepare(ClassLoader loader, String... mixinClassNames) {
        if (loader == null) throw new IllegalArgumentException("loader == null");
        if (mixinClassNames == null || mixinClassNames.length == 0) {
            throw new IllegalArgumentException("at least one mixin class name is required");
        }
        Class<?>[] classes = new Class<?>[mixinClassNames.length];
        for (int i = 0; i < mixinClassNames.length; i++) {
            try {
                classes[i] = Class.forName(mixinClassNames[i], false, loader);
            } catch (ClassNotFoundException e) {
                throw new MixtiException("Unable to load mixin class " + mixinClassNames[i], e);
            }
        }
        return prepare(classes);
    }

    public static InstrumentationLiveInstanceSource defaultLiveInstanceSource(Instrumentation inst) {
        return new InstrumentationLiveInstanceSource("instrumentation", inst);
    }

    private static Instrumentation ensureInstrumentation() {
        MixtiRuntime.bootstrap();
        Object property = System.getProperties().get(MixtiAgent.INSTRUMENTATION_KEY);
        if (property instanceof Instrumentation inst) {
            return inst;
        }
        throw new MixtiException("Mixti Instrumentation is not available for LoadedSchemaRuntime");
    }

    private static Class<?> findLoadedTarget(Instrumentation inst, ClassLoader loader, String targetInternal) {
        String binary = targetInternal.replace('/', '.');
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c.getName().equals(binary) && c.getClassLoader() == loader) {
                return c;
            }
        }
        return null;
    }

    private static void validateTarget(Class<?> targetClass, Group group) {
        String name = targetClass.getName();
        if (Modifier.isFinal(targetClass.getModifiers())) {
            throw new MixtiException("Cannot create klass-swap shadow for final target class " + name
                    + ": final targets cannot be subclassed; swap rejected. Use method-body mixins with "
                    + "FastSideTableMode for instance fields.");
        }
        String finalizer = findFinalizerOverride(targetClass);
        if (finalizer != null) {
            throw new MixtiException("Cannot create klass-swap shadow for target class " + name
                    + ": target overrides finalizer " + finalizer + "; klass swap skipped for finalizer safety.");
        }
        if (PREPARED.containsKey(targetClass)) {
            throw new MixtiException("Klass-swap shadow class was already generated for target " + name
                    + "; register all mixins targeting one class in a single LoadedSchemaRuntime.prepare batch.");
        }
        for (ParsedMixin parsed : group.mixins) {
            for (MixinDefinition.InjectionSpec spec : parsed.definition.injections) {
                if (spec.kind == MixinDefinition.Kind.WRAP_METHOD) {
                    throw new MixtiException("Target " + name + " is already loaded: @WrapMethod is not "
                            + "supported by the klass-swap shadow path (mixin "
                            + parsed.definition.mixinInternalName.replace('/', '.') + ")");
                }
            }
        }
    }

    private static String findFinalizerOverride(Class<?> targetClass) {
        for (Class<?> c = targetClass; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod("finalize");
                if (m.getParameterCount() == 0 && !Modifier.isStatic(m.getModifiers())) {
                    return c.getName() + ".finalize()V";
                }
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }
}
