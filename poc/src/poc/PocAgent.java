package poc;

import java.lang.instrument.Instrumentation;

public final class PocAgent {
    private PocAgent() {
    }

    public static void premain(String args, Instrumentation instrumentation) {
        System.getProperties().put("poc.instrumentation", instrumentation);
    }
}
