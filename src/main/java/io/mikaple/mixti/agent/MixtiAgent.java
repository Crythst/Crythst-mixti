package io.mikaple.mixti.agent;

import java.lang.instrument.Instrumentation;

/**
 * Minimal java-agent entry point; kept free of runtime/bytecode dependencies
 * and safe to load from any class loader. The instrumentation object is handed
 * to the runtime through a system property that every class loader can read.
 */
public final class MixtiAgent {
    public static final String INSTRUMENTATION_KEY = "io.mikaple.mixti.instrumentation";

    private MixtiAgent() {
    }

    public static void premain(String args, Instrumentation instrumentation) {
        install(instrumentation);
    }

    public static void agentmain(String args, Instrumentation instrumentation) {
        install(instrumentation);
    }

    private static void install(Instrumentation instrumentation) {
        System.getProperties().put(INSTRUMENTATION_KEY, instrumentation);
    }
}
