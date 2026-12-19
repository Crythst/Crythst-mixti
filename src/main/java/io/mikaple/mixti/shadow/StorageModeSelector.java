package io.mikaple.mixti.shadow;

import java.lang.instrument.Instrumentation;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;

/** Selects ExtMode when the shadow class's {@code $ext} field fits in existing padding, else SideTableMode. */
public final class StorageModeSelector {
    private static final Logger LOG = System.getLogger("io.mikaple.mixti.shadow");

    private StorageModeSelector() {
    }

    public record Selection(StorageMode mode, FieldLayoutProbe.LayoutInfo layout, String reason,
                            String logMessage) {
        public void log() {
            LOG.log(Level.INFO, logMessage);
        }
    }

    public static Selection select(Class<?> target, Class<?> shadow, Instrumentation instrumentation) {
        FieldLayoutProbe.LayoutInfo layout = FieldLayoutProbe.probe(target, shadow, instrumentation);
        boolean useExt = layout.extUsable();
        StorageMode mode = useExt
                ? new ExtMode(shadow, layout.extOffset())
                : SideTableMode.INSTANCE;
        String reason = useExt
                ? "ext: " + layout.reason()
                : "side-table fallback: " + layout.reason();
        String logMessage = "[Mixti][shadow] selected " + mode.name()
                + " for target=" + target.getName() + " shadow=" + shadow.getName()
                + " reason=" + reason + " layout=" + layout.describe();
        Selection selection = new Selection(mode, layout, reason, logMessage);
        selection.log();
        return selection;
    }

    public static Selection select(Class<?> target, Class<?> shadow, Object targetSample,
                                   Object shadowSample, Instrumentation instrumentation) {
        FieldLayoutProbe.LayoutInfo layout = FieldLayoutProbe.probe(
                target, shadow, targetSample, shadowSample, instrumentation);
        boolean useExt = layout.extUsable();
        StorageMode mode = useExt ? new ExtMode(shadow, layout.extOffset()) : SideTableMode.INSTANCE;
        String reason = useExt ? "ext: " + layout.reason() : "side-table fallback: " + layout.reason();
        String logMessage = "[Mixti][shadow] selected " + mode.name()
                + " for target=" + target.getName() + " shadow=" + shadow.getName()
                + " reason=" + reason + " layout=" + layout.describe();
        Selection selection = new Selection(mode, layout, reason, logMessage);
        selection.log();
        return selection;
    }
}
