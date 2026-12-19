package io.mikaple.mixti.test.targets;

public class AccessTarget {
    private int secret = 5;

    private int secretMethod(int a) {
        return a + secret;
    }

    public int publicSecret() {
        return secret;
    }
}
