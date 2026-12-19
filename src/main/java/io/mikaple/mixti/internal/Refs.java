package io.mikaple.mixti.internal;

import com.llamalad7.mixinextras.sugar.ref.LocalBooleanRef;
import com.llamalad7.mixinextras.sugar.ref.LocalByteRef;
import com.llamalad7.mixinextras.sugar.ref.LocalCharRef;
import com.llamalad7.mixinextras.sugar.ref.LocalDoubleRef;
import com.llamalad7.mixinextras.sugar.ref.LocalFloatRef;
import com.llamalad7.mixinextras.sugar.ref.LocalIntRef;
import com.llamalad7.mixinextras.sugar.ref.LocalLongRef;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.llamalad7.mixinextras.sugar.ref.LocalShortRef;

/** Runtime Local*Ref implementations used to implement MixinExtras @Share sugar. */
public final class Refs {
    private Refs() {
    }

    public static final class ObjectRef implements LocalRef<Object> {
        public Object value;

        public ObjectRef(Object value) {
            this.value = value;
        }

        @Override
        public Object get() {
            return value;
        }

        @Override
        public void set(Object value) {
            this.value = value;
        }
    }

    public static final class BooleanRef implements LocalBooleanRef {
        public boolean value;

        public BooleanRef(boolean value) {
            this.value = value;
        }

        @Override
        public boolean get() {
            return value;
        }

        @Override
        public void set(boolean value) {
            this.value = value;
        }
    }

    public static final class ByteRef implements LocalByteRef {
        public byte value;

        public ByteRef(byte value) {
            this.value = value;
        }

        @Override
        public byte get() {
            return value;
        }

        @Override
        public void set(byte value) {
            this.value = value;
        }
    }

    public static final class CharRef implements LocalCharRef {
        public char value;

        public CharRef(char value) {
            this.value = value;
        }

        @Override
        public char get() {
            return value;
        }

        @Override
        public void set(char value) {
            this.value = value;
        }
    }

    public static final class ShortRef implements LocalShortRef {
        public short value;

        public ShortRef(short value) {
            this.value = value;
        }

        @Override
        public short get() {
            return value;
        }

        @Override
        public void set(short value) {
            this.value = value;
        }
    }

    public static final class IntRef implements LocalIntRef {
        public int value;

        public IntRef(int value) {
            this.value = value;
        }

        @Override
        public int get() {
            return value;
        }

        @Override
        public void set(int value) {
            this.value = value;
        }
    }

    public static final class LongRef implements LocalLongRef {
        public long value;

        public LongRef(long value) {
            this.value = value;
        }

        @Override
        public long get() {
            return value;
        }

        @Override
        public void set(long value) {
            this.value = value;
        }
    }

    public static final class FloatRef implements LocalFloatRef {
        public float value;

        public FloatRef(float value) {
            this.value = value;
        }

        @Override
        public float get() {
            return value;
        }

        @Override
        public void set(float value) {
            this.value = value;
        }
    }

    public static final class DoubleRef implements LocalDoubleRef {
        public double value;

        public DoubleRef(double value) {
            this.value = value;
        }

        @Override
        public double get() {
            return value;
        }

        @Override
        public void set(double value) {
            this.value = value;
        }
    }
}
