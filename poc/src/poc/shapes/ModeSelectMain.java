package poc.shapes;

import io.mikaple.mixti.shadow.ModeSelector;
import jdk.internal.misc.Unsafe;

import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;

/** Demonstrates fixed selection order: direct-field -> IdMode -> fast-side-table with rejected reasons. */
public final class ModeSelectMain {
    private static final Unsafe U = Unsafe.getUnsafe();

    private ModeSelectMain() {
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "id";
        Instrumentation inst = (Instrumentation) System.getProperties().get("poc.instrumentation");
        if (inst == null) throw new IllegalStateException("missing Instrumentation");
        String targetName;
        String shadowName;
        String expected;
        if (mode.equals("id")) {
            targetName = "poc.shapes.WithByteShape";
            shadowName = "poc.shapes.WithByteShapeIdShadow";
            // IdMode is experimental and excluded from default product selection.
            expected = "fast-side-table";
        } else if (mode.equals("fallback")) {
            targetName = "poc.shapes.AllIntShape";
            shadowName = "poc.shapes.AllIntShapeIdShadow";
            expected = "fast-side-table";
        } else if (mode.equals("direct")) {
            targetName = "poc.shapes.ReserveTarget";
            shadowName = "poc.shapes.ReserveTargetShadow";
            expected = "direct-field";
        } else {
            throw new IllegalArgumentException("mode: id|fallback|direct");
        }
        Class<?> target = Class.forName(targetName);
        String simple = shadowName.substring(shadowName.lastIndexOf('.') + 1);
        byte[] bytes;
        try (InputStream in = ModeSelectMain.class.getResourceAsStream("/poc/shapes/" + simple + ".class")) {
            if (in == null) throw new IllegalStateException("missing resource " + simple);
            bytes = in.readAllBytes();
        }
        Class<?> shadow = MethodHandles.privateLookupIn(target, MethodHandles.lookup()).defineClass(bytes);
        ModeSelector.Selection selection = ModeSelector.select(target, shadow, inst);
        System.out.println("MODE_SELECT mode=" + mode + " expected=" + expected
                + " selected=" + selection.selected() + " log=" + selection.logMessage());
        if (!expected.equals(selection.selected())) {
            System.out.println("SEVERE_DEFECT mode select mismatch expected=" + expected
                    + " actual=" + selection.selected());
            throw new AssertionError("mode mismatch");
        }
        if (!selection.logMessage().contains("id=experimental-disabled")) {
            System.out.println("SEVERE_DEFECT mode select missing experimental IdMode notice");
            throw new AssertionError("missing id experimental-disabled notice");
        }
    }
}
