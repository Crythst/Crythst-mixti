package poc;

import java.lang.instrument.Instrumentation;
import java.util.Map;
import java.util.Set;

/** Premain agent testing Instrumentation.redefineModule export of jdk.internal.misc. */
public final class AddExportsAgent {
    private AddExportsAgent() {
    }

    public static void premain(String agentArgs, Instrumentation instrumentation) {
        Module javaBase = Object.class.getModule();
        Module unnamed = ClassLoader.getSystemClassLoader().getUnnamedModule();
        try {
            instrumentation.redefineModule(
                    javaBase,
                    Set.of(),
                    Map.of("jdk.internal.misc", Set.of(unnamed)),
                    Map.of(),
                    Set.of(),
                    Map.of());
            System.out.println("ADDEXPORTS_AGENT_OK module=" + javaBase.getName()
                    + " pkg=jdk.internal.misc target=" + unnamed);
            System.out.flush();
        } catch (Throwable t) {
            System.out.println("ADDEXPORTS_AGENT_FAIL " + t);
            t.printStackTrace(System.out);
            System.out.flush();
            throw t;
        }
    }
}
