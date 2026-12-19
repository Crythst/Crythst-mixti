package io.mikaple.mixti.shadow.loaded.fixtures;

public class LoadedSchemaTarget {
    private int value;
    private int secret;

    public LoadedSchemaTarget() {
        this(7);
    }

    public LoadedSchemaTarget(int value) {
        this.value = value;
        this.secret = value * 10;
    }

    public int getValue() {
        return value;
    }

    public int compute(int x) {
        return x + value;
    }

    public String greet(String s) {
        return "old:" + s + ":" + value;
    }

    public int bump(int delta) {
        value += delta;
        return value;
    }

    public static LoadedSchemaTarget create(int value) {
        return new LoadedSchemaTarget(value);
    }

    public static LoadedSchemaTarget createDefault() {
        return new LoadedSchemaTarget();
    }

    public LoadedSchemaTarget copy() {
        return new LoadedSchemaTarget(value);
    }

    private int hidden(int x) {
        return x * 3 + value;
    }

    private int hiddenShadowMethod(int x) {
        return x * 2;
    }
}
