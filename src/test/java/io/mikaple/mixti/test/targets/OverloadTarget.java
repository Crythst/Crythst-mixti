package io.mikaple.mixti.test.targets;

public class OverloadTarget {
    public int foo(String s) {
        return s.length();
    }

    public int foo(Integer i) {
        return i;
    }
}
