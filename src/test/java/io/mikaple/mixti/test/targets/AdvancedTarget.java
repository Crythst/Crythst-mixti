package io.mikaple.mixti.test.targets;

public class AdvancedTarget {
    private int field = 5;

    public int get() {
        return 7;
    }

    public int storeLoad(int x) {
        int y = x + 1;
        return y * 2;
    }

    public int loadMethod(int x) {
        return x * 2;
    }

    public String make() {
        return new StringBuilder("a").toString();
    }

    public int fieldValue() {
        return field;
    }

    public boolean isString(Object value) {
        return value instanceof String;
    }
}
