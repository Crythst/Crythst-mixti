package io.mikaple.mixti.shadow.loaded.fixtures;

public interface LoadedSchemaApi {
    int added(int x);
    int getSecret();
    void setSecret(int value);
    int callHidden(int x);
    int sideCounter();
    int viaShadow(int x);
}
