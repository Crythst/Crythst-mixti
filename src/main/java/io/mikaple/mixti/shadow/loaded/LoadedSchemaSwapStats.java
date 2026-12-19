package io.mikaple.mixti.shadow.loaded;

/** Statistics for one explicit loaded-schema batch swap call. */
public final class LoadedSchemaSwapStats {
    public long observed;
    public long swapped;
    public long skippedAlreadyShadow;
    public long skippedFinal;
    public long skippedClassMismatch;
    public long swapFailed;

    public String summary() {
        return "observed=" + observed + " swapped=" + swapped
                + " skippedAlreadyShadow=" + skippedAlreadyShadow
                + " skippedFinal=" + skippedFinal
                + " skippedClassMismatch=" + skippedClassMismatch
                + " swapFailed=" + swapFailed;
    }
}
