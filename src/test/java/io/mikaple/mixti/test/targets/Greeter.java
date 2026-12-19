package io.mikaple.mixti.test.targets;

public class Greeter {
    private int count = 1;

    public int add(int a, int b) {
        return a + b;
    }

    public long compute(long x) {
        return x + count;
    }

    public void bump(int delta) {
        count += delta;
    }

    public int getCount() {
        return count;
    }

    public int callHelper(int x) {
        return localHelper(x) + 1;
    }

    private int localHelper(int x) {
        return x * 2;
    }

    public String greet(String name) {
        return String.valueOf(name.length()) + ":" + name;
    }

    public int overwriteMe(int x) {
        return x + 1;
    }

    private static int staticCounter;

    public static int getStaticCounter() {
        return staticCounter;
    }

    public static int staticAdd(int a, int b) {
        return a + b;
    }
}
