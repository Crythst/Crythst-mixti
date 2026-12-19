package io.mikaple.mixti.test.targets;

public class ExtrasTarget {
    private int observed;

    public int add(int a, int b) {
        return a + b;
    }

    public int staticCall(int x) {
        return Math.max(x, 3);
    }

    public String instanceCall(String s) {
        return s.trim().toUpperCase();
    }

    public int wrapCondition(int x) {
        return Math.max(x, 5) + 10;
    }

    public int modifyExpression(int x) {
        return Math.max(x, 1) + Math.min(x, 2);
    }

    public int modifyReturn(int x) {
        return x * 2;
    }

    public String modifyReceiver(String s) {
        return s.trim();
    }

    public int modifyVariable(String tag, int n) {
        return n;
    }

    public int modifyArg(int x) {
        return Math.max(x, 100);
    }

    public int modifyArgs(int x) {
        return Math.max(x, 5);
    }

    public int modifyConstant(int x) {
        return x + 7;
    }

    public int shared(int x) {
        int a = Math.max(x, 1);
        int b = Math.max(x, 2);
        return a + b;
    }

    public int localSugar(int x) {
        int local = x + 10;
        return Math.max(local, 0);
    }

    public int getObserved() {
        return observed;
    }
}
