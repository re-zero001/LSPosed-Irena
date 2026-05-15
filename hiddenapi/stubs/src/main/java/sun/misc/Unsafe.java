package sun.misc;

import java.lang.reflect.Field;

public final class Unsafe {
    private static final Unsafe theUnsafe = null;

    private Unsafe() {
    }

    public native long objectFieldOffset(Field field);

    public native int getInt(Object obj, long offset);

    public native int getIntVolatile(Object obj, long offset);

    public native void putBoolean(Object obj, long offset, boolean value);

    public native void putByte(Object obj, long offset, byte value);

    public native void putShort(Object obj, long offset, short value);

    public native void putChar(Object obj, long offset, char value);

    public native void putInt(Object obj, long offset, int value);

    public native void putIntVolatile(Object obj, long offset, int value);

    public native void putFloat(Object obj, long offset, float value);

    public native void putLong(Object obj, long offset, long value);

    public native void putLongVolatile(Object obj, long offset, long value);

    public native void putDouble(Object obj, long offset, double value);

    public native void putObject(Object obj, long offset, Object value);

    public native void putObjectVolatile(Object obj, long offset, Object value);

    public native boolean compareAndSwapInt(Object obj, long offset, int expected, int value);
}
