package io.mikaple.mixti.shadow.loaded.fixtures;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Static roots discovered by InstrumentationLiveInstanceSource for repository tests. */
public final class Stage4InstanceHolder {
    public static final List<Object> mainTargets = new CopyOnWriteArrayList<>();
    public static final List<Object> finalTargets = new CopyOnWriteArrayList<>();
    public static final List<Object> finalizerTargets = new CopyOnWriteArrayList<>();

    private Stage4InstanceHolder() {
    }
}
