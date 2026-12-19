package io.mikaple.mixti.shadow.loaded;

import java.util.List;

/** Report for loaded-class NEW-point rewriting. */
public record NewPointRewriteReport(int candidateClasses, int rewrittenSites, List<String> targets) {
}
