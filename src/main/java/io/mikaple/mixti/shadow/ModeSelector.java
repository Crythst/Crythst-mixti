package io.mikaple.mixti.shadow;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;

/**
 * Product storage-mode selection with a fixed priority:
 * direct load-time reserved field -> IdMode int handle -> lock-free striped side table.
 * Every candidate's availability and reason are recorded and logged.
 */
public final class ModeSelector {
    private static final Logger LOG = System.getLogger("io.mikaple.mixti.shadow");

    private ModeSelector() {
    }

    public record Selection(StorageMode mode, String selected, FieldLayoutProbe.HandleLayout idLayout,
                            List<String> candidateReasons, String logMessage) {
        public void log() {
            LOG.log(Level.INFO, logMessage);
        }
    }

    public static Selection select(Class<?> target, Class<?> shadow, Instrumentation instrumentation) {
        List<String> reasons = new ArrayList<>();
        DirectFieldMode direct = null;
        String directReason = DirectFieldMode.unavailableReason(target);
        if (directReason == null) {
            direct = new DirectFieldMode(target);
            reasons.add("direct-field=available(selected): target declares load-time reserved $mixti_ext");
        } else {
            reasons.add("direct-field=unavailable: " + directReason);
        }

        // IdMode is kept experimental and is deliberately excluded from the default
        // selection order. Probe the layout only to report why it would fit or not.
        FieldLayoutProbe.HandleLayout idLayout = null;
        String idProbe;
        if (shadow == null) {
            idProbe = "no shadow class with $id provided";
        } else if (instrumentation == null) {
            idProbe = "no Instrumentation for slack probe";
        } else {
            idLayout = FieldLayoutProbe.probeIntHandle(target, shadow, instrumentation);
            idProbe = idLayout.reason();
        }
        reasons.add("id=experimental-disabled: IdMode is experimental and excluded from default selection"
                + " (probe=" + idProbe + ")");

        StorageMode chosen;
        if (direct != null) {
            chosen = direct;
            reasons.add("fast-side-table=available(not-selected): fallback lower priority");
        } else {
            chosen = FastSideTableMode.INSTANCE;
            reasons.add("fast-side-table=available(selected): default fallback (direct-field unavailable; IdMode experimental)");
        }
        String selected = chosen.name();
        String logMessage = "[Mixti][shadow] selected " + selected
                + " for target=" + (target == null ? "null" : target.getName())
                + " shadow=" + (shadow == null ? "null" : shadow.getName())
                + " order=[direct-field, fast-side-table] (id=experimental-disabled)"
                + " candidates=[" + String.join("; ", reasons) + "]"
                + (idLayout == null ? "" : " layout=[" + idLayout.describe() + "]");
        Selection selection = new Selection(chosen, selected, idLayout, List.copyOf(reasons), logMessage);
        selection.log();
        return selection;
    }
}
