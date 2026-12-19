package io.mikaple.mixti.agent;

/**
 * Tiny helper process used for dynamic attach. Attaching from a child process
 * avoids the JVM's self-attach restriction without requiring any launch flags.
 */
public final class AttachHelper {
    private AttachHelper() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: AttachHelper <pid> <agent-jar>");
        }
        String pid = args[0];
        String agentJar = args[1];
        Class<?> vmClass = Class.forName("com.sun.tools.attach.VirtualMachine");
        Object vm = vmClass.getMethod("attach", String.class).invoke(null, pid);
        try {
            vmClass.getMethod("loadAgent", String.class).invoke(vm, agentJar);
        } finally {
            try {
                vmClass.getMethod("detach").invoke(vm);
            } catch (Throwable ignored) {
            }
        }
    }
}
