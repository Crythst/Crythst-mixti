package io.mikaple.mixti.shadow;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Probes instance-field layout, tail slack and the offset of a shadow class's {@code $ext} field. */
public final class FieldLayoutProbe {
    private static final sun.misc.Unsafe UNSAFE = findUnsafe();

    private FieldLayoutProbe() {
    }

    public record LayoutInfo(
            Class<?> target,
            Class<?> shadow,
            long targetSize,
            long shadowSize,
            int refSize,
            int maxFieldEnd,
            int tailSlack,
            int fieldCount,
            boolean hasExtField,
            boolean extIsReference,
            int extOffset,
            int extSize,
            boolean overlapsTargetField,
            boolean sameInstanceSize,
            boolean otherFieldsSameOffsets,
            boolean extInSlack,
            boolean compactHeader,
            String reason) {

        public boolean extUsable() {
            return extInSlack;
        }

        public String describe() {
            return "target=" + target.getName()
                    + " shadow=" + shadow.getName()
                    + " layout=" + (compactHeader ? "compact" : "noncompact")
                    + " refSize=" + refSize
                    + " targetSize=" + targetSize
                    + " shadowSize=" + shadowSize
                    + " maxFieldEnd=" + maxFieldEnd
                    + " tailSlack=" + tailSlack
                    + " fields=" + fieldCount
                    + " extField=" + hasExtField
                    + " extRef=" + extIsReference
                    + " extOffset=" + extOffset
                    + " extSize=" + extSize
                    + " overlaps=" + overlapsTargetField
                    + " sameSize=" + sameInstanceSize
                    + " otherFieldsSame=" + otherFieldsSameOffsets
                    + " inSlack=" + extInSlack
                    + " reason=" + reason;
        }
    }

    public static LayoutInfo probe(Class<?> target, Class<?> shadow, Instrumentation instrumentation) {
        if (target == null || shadow == null || instrumentation == null) {
            throw new IllegalArgumentException("target, shadow and instrumentation are required");
        }
        Object targetSample = allocateSample(target);
        Object shadowSample = allocateSample(shadow);
        return probe(target, shadow, targetSample, shadowSample, instrumentation);
    }

    public static LayoutInfo probe(Class<?> target, Class<?> shadow, Object targetSample,
                                   Object shadowSample, Instrumentation instrumentation) {
        if (target == null || shadow == null || targetSample == null || shadowSample == null
                || instrumentation == null) {
            throw new IllegalArgumentException("target, shadow, samples and instrumentation are required");
        }
        if (!target.isInstance(targetSample)) {
            throw new IllegalArgumentException("targetSample is not an instance of " + target.getName());
        }
        if (!shadow.isInstance(shadowSample)) {
            throw new IllegalArgumentException("shadowSample is not an instance of " + shadow.getName());
        }
        int refSize = UNSAFE.arrayIndexScale(Object[].class);
        long targetSize = instrumentation.getObjectSize(targetSample);
        long shadowSize = instrumentation.getObjectSize(shadowSample);
        boolean compactHeader = detectCompactHeader(target, shadow);

        Map<String, Integer> targetFields = new LinkedHashMap<>();
        List<FieldRange> ranges = new ArrayList<>();
        int maxFieldEnd = 0;
        for (Class<?> c = target; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                String key = fieldKey(c, f);
                int offset = (int) UNSAFE.objectFieldOffset(f);
                int size = fieldSize(f.getType(), refSize);
                targetFields.put(key, offset);
                ranges.add(new FieldRange(offset, offset + size, key));
                maxFieldEnd = Math.max(maxFieldEnd, offset + size);
            }
        }
        if (targetFields.isEmpty()) {
            maxFieldEnd = compactHeader ? 8 : (int) targetSize;
        }
        ranges.sort(Comparator.comparingInt(FieldRange::start));

        Map<String, Integer> shadowFields = new LinkedHashMap<>();
        Field extField = null;
        for (Class<?> c = shadow; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                String key = fieldKey(c, f);
                if (f.getName().equals("$ext") && c == shadow) {
                    extField = f;
                } else {
                    shadowFields.put(key, (int) UNSAFE.objectFieldOffset(f));
                }
            }
        }
        boolean otherFieldsSameOffsets = targetFields.equals(shadowFields);
        boolean hasExt = extField != null;
        boolean extIsReference = hasExt && !extField.getType().isPrimitive();
        int extOffset = hasExt ? (int) UNSAFE.objectFieldOffset(extField) : -1;
        int extSize = hasExt ? fieldSize(extField.getType(), refSize) : 0;

        boolean overlaps = false;
        if (hasExt) {
            for (FieldRange r : ranges) {
                if (extOffset < r.end && extOffset + extSize > r.start) {
                    overlaps = true;
                    break;
                }
            }
        }
        boolean sameInstanceSize = targetSize == shadowSize;
        boolean extInsideObject = hasExt && extOffset >= 0 && extOffset + extSize <= targetSize;
        boolean extInSlack = hasExt && extIsReference && sameInstanceSize && otherFieldsSameOffsets
                && !overlaps && extInsideObject;
        int tailSlack = (int) Math.max(0L, targetSize - maxFieldEnd);
        String reason;
        if (!hasExt) {
            reason = "shadow has no declared $ext field";
        } else if (!extIsReference) {
            reason = "$ext is primitive, not a reference field";
        } else if (!sameInstanceSize) {
            reason = "adding $ext grows instance size from " + targetSize + " to " + shadowSize;
        } else if (!otherFieldsSameOffsets) {
            reason = "existing field offsets differ between target and shadow";
        } else if (overlaps) {
            reason = "$ext offset " + extOffset + " overlaps an existing target field";
        } else if (!extInsideObject) {
            reason = "$ext range [" + extOffset + "," + (extOffset + extSize)
                    + ") is outside target size " + targetSize;
        } else {
            boolean inTail = extOffset >= maxFieldEnd;
            reason = "$ext range [" + extOffset + "," + (extOffset + extSize)
                    + ") fits existing padding (tailSlack=" + tailSlack
                    + ", placement=" + (inTail ? "tailSlack" : "interiorPadding") + ")";
        }
        return new LayoutInfo(target, shadow, targetSize, shadowSize, refSize, maxFieldEnd, tailSlack,
                targetFields.size(), hasExt, extIsReference, extOffset, extSize, overlaps,
                sameInstanceSize, otherFieldsSameOffsets, extInSlack, compactHeader, reason);
    }

    /** Layout probe for the int {@code $id} handle field of an IdMode shadow class. */
    public record HandleLayout(
            Class<?> target,
            Class<?> shadow,
            long targetSize,
            long shadowSize,
            int maxFieldEnd,
            int tailSlack,
            int handleSize,
            int handleOffset,
            boolean overlapsTargetField,
            boolean sameInstanceSize,
            boolean otherFieldsSameOffsets,
            boolean handleInSlack,
            boolean compactHeader,
            String reason) {
        public boolean usable() {
            return handleInSlack;
        }

        public String describe() {
            return "target=" + target.getName()
                    + " shadow=" + shadow.getName()
                    + " layout=" + (compactHeader ? "compact" : "noncompact")
                    + " targetSize=" + targetSize
                    + " shadowSize=" + shadowSize
                    + " maxFieldEnd=" + maxFieldEnd
                    + " tailSlack=" + tailSlack
                    + " handleField=$id"
                    + " handleType=int"
                    + " handleSize=" + handleSize
                    + " handleOffset=" + handleOffset
                    + " overlaps=" + overlapsTargetField
                    + " sameSize=" + sameInstanceSize
                    + " otherFieldsSame=" + otherFieldsSameOffsets
                    + " inSlack=" + handleInSlack
                    + " reason=" + reason;
        }
    }

    /**
     * Probes a shadow class declaring {@code int $id} using the same slack rules as
     * {@link #probe(Class, Class, Instrumentation)}, with a 4-byte int handle criterion.
     */
    public static HandleLayout probeIntHandle(Class<?> target, Class<?> shadow,
                                              Instrumentation instrumentation) {
        if (target == null || shadow == null || instrumentation == null) {
            throw new IllegalArgumentException("target, shadow and instrumentation are required");
        }
        Object targetSample = allocateSample(target);
        Object shadowSample = allocateSample(shadow);
        int refSize = UNSAFE.arrayIndexScale(Object[].class);
        long targetSize = instrumentation.getObjectSize(targetSample);
        long shadowSize = instrumentation.getObjectSize(shadowSample);
        boolean compactHeader = detectCompactHeader(target, shadow);
        Map<String, Integer> targetFields = new LinkedHashMap<>();
        List<FieldRange> ranges = new ArrayList<>();
        int maxFieldEnd = 0;
        for (Class<?> c = target; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                String key = fieldKey(c, f);
                int offset = (int) UNSAFE.objectFieldOffset(f);
                int size = fieldSize(f.getType(), refSize);
                targetFields.put(key, offset);
                ranges.add(new FieldRange(offset, offset + size, key));
                maxFieldEnd = Math.max(maxFieldEnd, offset + size);
            }
        }
        if (targetFields.isEmpty()) {
            maxFieldEnd = compactHeader ? 8 : (int) targetSize;
        }
        Map<String, Integer> shadowFields = new LinkedHashMap<>();
        Field idField = null;
        for (Class<?> c = shadow; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                String key = fieldKey(c, f);
                if (f.getName().equals("$id") && c == shadow) {
                    idField = f;
                } else {
                    shadowFields.put(key, (int) UNSAFE.objectFieldOffset(f));
                }
            }
        }
        boolean otherFieldsSameOffsets = targetFields.equals(shadowFields);
        boolean hasId = idField != null;
        boolean idIsInt = hasId && idField.getType() == int.class;
        int handleOffset = hasId ? (int) UNSAFE.objectFieldOffset(idField) : -1;
        int handleSize = 4;
        boolean overlaps = false;
        if (hasId) {
            for (FieldRange r : ranges) {
                if (handleOffset < r.end && handleOffset + handleSize > r.start) {
                    overlaps = true;
                    break;
                }
            }
        }
        boolean sameInstanceSize = targetSize == shadowSize;
        int tailSlack = (int) Math.max(0L, targetSize - maxFieldEnd);
        boolean insideObject = hasId && handleOffset >= 0 && handleOffset + handleSize <= targetSize;
        boolean handleInSlack = hasId && idIsInt && sameInstanceSize && otherFieldsSameOffsets
                && !overlaps && insideObject && tailSlack >= handleSize;
        String reason;
        if (!hasId) {
            reason = "shadow has no declared $id field";
        } else if (!idIsInt) {
            reason = "$id is not an int field";
        } else if (!sameInstanceSize) {
            reason = "adding $id grows instance size from " + targetSize + " to " + shadowSize;
        } else if (!otherFieldsSameOffsets) {
            reason = "existing field offsets differ between target and shadow";
        } else if (overlaps) {
            reason = "$id offset " + handleOffset + " overlaps an existing target field";
        } else if (!insideObject) {
            reason = "$id range [" + handleOffset + "," + (handleOffset + handleSize)
                    + ") is outside target size " + targetSize;
        } else if (tailSlack < handleSize) {
            reason = "tailSlack " + tailSlack + " < required 4-byte $id handle";
        } else {
            boolean inTail = handleOffset >= maxFieldEnd;
            reason = "$id range [" + handleOffset + "," + (handleOffset + handleSize)
                    + ") fits existing padding (tailSlack=" + tailSlack
                    + ", placement=" + (inTail ? "tailSlack" : "interiorPadding") + ")";
        }
        return new HandleLayout(target, shadow, targetSize, shadowSize, maxFieldEnd, tailSlack,
                handleSize, handleOffset, overlaps, sameInstanceSize, otherFieldsSameOffsets,
                handleInSlack, compactHeader, reason);
    }

    private record FieldRange(int start, int end, String key) {
    }

    private static String fieldKey(Class<?> owner, Field field) {
        return owner.getName() + "#" + field.getName() + ":" + field.getType().getName();
    }

    public static int fieldSize(Class<?> type, int refSize) {
        if (type == boolean.class || type == byte.class) return 1;
        if (type == char.class || type == short.class) return 2;
        if (type == int.class || type == float.class) return 4;
        if (type == long.class || type == double.class) return 8;
        if (type.isArray() || type.isPrimitive()) return refSize;
        return refSize;
    }

    public static int referenceSize() {
        return UNSAFE.arrayIndexScale(Object[].class);
    }

    private static boolean detectCompactHeader(Class<?> target, Class<?> shadow) {
        try {
            Object t = UNSAFE.allocateInstance(target);
            Object s = UNSAFE.allocateInstance(shadow);
            return UNSAFE.getLong(t, 0L) != UNSAFE.getLong(s, 0L);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object allocateSample(Class<?> type) {
        try {
            return UNSAFE.allocateInstance(type);
        } catch (InstantiationException e) {
            throw new IllegalStateException("Cannot allocate sample instance of " + type.getName(), e);
        }
    }

    private static sun.misc.Unsafe findUnsafe() {
        try {
            Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (sun.misc.Unsafe) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError("Unable to obtain sun.misc.Unsafe: " + e);
        }
    }
}
