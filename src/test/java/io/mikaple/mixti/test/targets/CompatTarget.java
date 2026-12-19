package io.mikaple.mixti.test.targets;

public class CompatTarget {
    private int value;
    public int observed;
    private int log;

    public CompatTarget(int x) {
        this.value = x * 2;
    }

    public int get() {
        return value;
    }

    public int lambdaUse() {
        return -1;
    }

    public int wrapShared(int x) {
        int a = Math.max(x, 1);
        int b = Math.max(x, 2);
        return a + b;
    }
}
