package io.mikaple.mixti.shadow.loaded.fixtures;

public class FinalizerBase {
    @SuppressWarnings("removal")
    @Override
    protected void finalize() throws Throwable {
        super.finalize();
    }
}
