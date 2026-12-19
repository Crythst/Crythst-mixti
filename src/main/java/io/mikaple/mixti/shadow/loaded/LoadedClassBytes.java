package io.mikaple.mixti.shadow.loaded;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Reads original class-file bytes for loaded classes via their class loader resources. */
final class LoadedClassBytes {
    private LoadedClassBytes() {
    }

    static byte[] read(Class<?> type) {
        if (type == null || type.isArray() || type.isPrimitive()) return null;
        String resource = type.getName().replace('.', '/') + ".class";
        InputStream candidate = type.getResourceAsStream("/" + resource);
        if (candidate == null && type.getClassLoader() != null) {
            candidate = type.getClassLoader().getResourceAsStream(resource);
        }
        if (candidate == null) {
            candidate = ClassLoader.getSystemResourceAsStream(resource);
        }
        if (candidate == null) return null;
        final InputStream in = candidate;
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            in.transferTo(out);
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    static byte[] read(ClassLoader loader, String internalName) {
        String resource = internalName + ".class";
        InputStream in = loader == null ? ClassLoader.getSystemResourceAsStream(resource)
                : loader.getResourceAsStream(resource);
        if (in == null) return null;
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            in.transferTo(out);
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }
}
