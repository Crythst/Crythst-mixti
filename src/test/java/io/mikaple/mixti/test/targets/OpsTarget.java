package io.mikaple.mixti.test.targets;

public class OpsTarget {
    private int hookCount;
    private final StringBuilder log = new StringBuilder();

    public int multiReturn(int x) {
        if (x < 0) {
            return -1;
        }
        return x;
    }

    public void callVoid(String s) {
        log.append(s);
    }

    public String getLog() {
        return log.toString();
    }

    public int receiverRedirect(int x) {
        return Integer.valueOf(x).compareTo(10);
    }

    public static int staticOverwrite(int x) {
        return x + 1;
    }

    public int invokeHook(int x) {
        return Math.max(x, 5);
    }

    public int getHookCount() {
        return hookCount;
    }

    public long doubleMe(long v) {
        return v * 2;
    }

    public void invokeVoid(StringBuilder sb, int x) {
        String.valueOf(x);
        sb.append("after");
    }

    public int invokeNonVoid(int x) {
        return Math.max(x, 5) + 1;
    }

    public int invokeNonVoidAfter(int x) {
        return Math.max(x, 5) + 1;
    }
}
