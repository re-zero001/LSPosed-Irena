/*
 * This file is part of LSPosed.
 *
 * LSPosed is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * LSPosed is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with LSPosed.  If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (C) 2026 LSPosed Contributors
 */

package de.robv.android.xposed;

import android.graphics.Point;
import android.os.Build;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

import sun.misc.Unsafe;

final class UnsafeFieldSetter {
    private UnsafeFieldSetter() {
    }

    private static final boolean REQUIRES_STATIC_FINAL_BYPASS =
            Build.VERSION.SDK_INT >= 37 || (Build.VERSION.SDK_INT == 36 && Build.VERSION.PREVIEW_SDK_INT > 0);

    static boolean shouldBypass(Field field) {
        return REQUIRES_STATIC_FINAL_BYPASS
                && Modifier.isStatic(field.getModifiers())
                && Modifier.isFinal(field.getModifiers());
    }

    static void set(Field field, Class<?> primitiveType, Object obj, Object value) {
        var modifiers = field.getModifiers();
        if (Modifier.isStatic(modifiers)) {
            setUnchecked(field, primitiveType, field.getDeclaringClass(), value, Modifier.isVolatile(modifiers));
            return;
        }
        if (obj == null) {
            throw new NullPointerException("null receiver");
        }
        var declaringClass = field.getDeclaringClass();
        if (!declaringClass.isInstance(obj)) {
            throw new IllegalArgumentException("Expected receiver of type " + declaringClass.getTypeName()
                    + ", but got " + obj.getClass().getTypeName());
        }
        setUnchecked(field, primitiveType, obj, value, Modifier.isVolatile(modifiers));
    }

    private static void setUnchecked(Field field, Class<?> primitiveType, Object obj, Object value, boolean isVolatile) {
        try {
            field.setAccessible(true);
            field.get(obj);
        } catch (IllegalAccessException | IllegalArgumentException ignored) {
        }

        var unsafe = Lazy.UNSAFE;
        var offset = unsafe.getInt(field, Lazy.FIELD_OFFSET_OFFSET);
        var type = field.getType();
        if (type == Boolean.TYPE) {
            if (primitiveType != type && !(value instanceof Boolean)) {
                throw invalidPrimitiveConversion(field, type, value);
            }
            var booleanValue = (Boolean) value;
            if (isVolatile) {
                putByteVolatile(obj, offset, booleanValue ? 1 : 0);
            } else {
                unsafe.putBoolean(obj, offset, booleanValue);
            }
        } else if (type == Byte.TYPE) {
            if (primitiveType != type && !(value instanceof Byte)) {
                throw invalidPrimitiveConversion(field, type, value);
            }
            var byteValue = (Byte) value;
            if (isVolatile) {
                putByteVolatile(obj, offset, byteValue & 0xff);
            } else {
                unsafe.putByte(obj, offset, byteValue);
            }
        } else if (type == Short.TYPE) {
            if (primitiveType != type && !(value instanceof Short) && !(value instanceof Byte)) {
                throw invalidPrimitiveConversion(field, type, value);
            }
            var shortValue = ((Number) value).shortValue();
            if (isVolatile) {
                putShortVolatile(obj, offset, shortValue & 0xffff);
            } else {
                unsafe.putShort(obj, offset, shortValue);
            }
        } else if (type == Character.TYPE) {
            if (primitiveType != type && !(value instanceof Character)) {
                throw invalidPrimitiveConversion(field, type, value);
            }
            var charValue = (Character) value;
            if (isVolatile) {
                putShortVolatile(obj, offset, charValue);
            } else {
                unsafe.putChar(obj, offset, charValue);
            }
        } else if (type == Integer.TYPE) {
            if (primitiveType != type && !(value instanceof Integer) && !(value instanceof Short) && !(value instanceof Byte)) {
                throw invalidPrimitiveConversion(field, type, value);
            }
            var intValue = ((Number) value).intValue();
            if (isVolatile) {
                unsafe.putIntVolatile(obj, offset, intValue);
            } else {
                unsafe.putInt(obj, offset, intValue);
            }
        } else if (type == Float.TYPE) {
            if (primitiveType != type && !(value instanceof Float) && !(value instanceof Integer)
                    && !(value instanceof Short) && !(value instanceof Byte)) {
                throw invalidPrimitiveConversion(field, type, value);
            }
            var floatValue = ((Number) value).floatValue();
            if (isVolatile) {
                unsafe.putIntVolatile(obj, offset, Float.floatToRawIntBits(floatValue));
            } else {
                unsafe.putFloat(obj, offset, floatValue);
            }
        } else if (type == Long.TYPE) {
            if (primitiveType != type && !(value instanceof Long) && !(value instanceof Integer)
                    && !(value instanceof Short) && !(value instanceof Byte)) {
                throw invalidPrimitiveConversion(field, type, value);
            }
            var longValue = ((Number) value).longValue();
            if (isVolatile) {
                unsafe.putLongVolatile(obj, offset, longValue);
            } else {
                unsafe.putLong(obj, offset, longValue);
            }
        } else if (type == Double.TYPE) {
            if (primitiveType != type && !(value instanceof Number)) {
                throw invalidPrimitiveConversion(field, type, value);
            }
            var doubleValue = ((Number) value).doubleValue();
            if (isVolatile) {
                unsafe.putLongVolatile(obj, offset, Double.doubleToRawLongBits(doubleValue));
            } else {
                unsafe.putDouble(obj, offset, doubleValue);
            }
        } else {
            if (primitiveType != null) {
                throw new IllegalArgumentException("Not a primitive field: " + type.getTypeName()
                        + ' ' + field.getDeclaringClass().getTypeName() + '.' + field.getName());
            }
            if (value != null && !type.isInstance(value)) {
                throw invalidValue(field, type, value);
            }
            if (isVolatile) {
                unsafe.putObjectVolatile(obj, offset, value);
            } else {
                unsafe.putObject(obj, offset, value);
            }
        }
    }

    private static void putShortVolatile(Object obj, long offset, int value) {
        var alignedOffset = offset & ~3L;
        while (true) {
            var oldValue = Lazy.UNSAFE.getIntVolatile(obj, alignedOffset);
            var newValue = alignedOffset == offset
                    ? (oldValue & 0xffff0000) | value
                    : (oldValue & 0x0000ffff) | (value << 16);
            if (Lazy.UNSAFE.compareAndSwapInt(obj, alignedOffset, oldValue, newValue)) {
                return;
            }
        }
    }

    private static void putByteVolatile(Object obj, long offset, int value) {
        var alignedOffset = offset & ~3L;
        while (true) {
            var oldValue = Lazy.UNSAFE.getIntVolatile(obj, alignedOffset);
            var shift = (int) (offset - alignedOffset) * 8;
            var newValue = (oldValue & ~(0xff << shift)) | (value << shift);
            if (Lazy.UNSAFE.compareAndSwapInt(obj, alignedOffset, oldValue, newValue)) {
                return;
            }
        }
    }

    private static IllegalArgumentException invalidPrimitiveConversion(Field field, Class<?> type, Object value) {
        if (!(value instanceof Number) && !(value instanceof Boolean) && !(value instanceof Character)) {
            return invalidValue(field, type, value);
        }
        var valueType = value.getClass();
        if (valueType == Boolean.class) {
            valueType = Boolean.TYPE;
        } else if (valueType == Byte.class) {
            valueType = Byte.TYPE;
        } else if (valueType == Short.class) {
            valueType = Short.TYPE;
        } else if (valueType == Character.class) {
            valueType = Character.TYPE;
        } else if (valueType == Integer.class) {
            valueType = Integer.TYPE;
        } else if (valueType == Float.class) {
            valueType = Float.TYPE;
        } else if (valueType == Long.class) {
            valueType = Long.TYPE;
        } else if (valueType == Double.class) {
            valueType = Double.TYPE;
        }
        return new IllegalArgumentException("Invalid primitive conversion from "
                + valueType.getTypeName() + " to " + type.getTypeName());
    }

    private static IllegalArgumentException invalidValue(Field field, Class<?> type, Object value) {
        return new IllegalArgumentException("field " + field.getDeclaringClass().getTypeName()
                + '.' + field.getName() + " has type " + type.getTypeName()
                + ", got " + (value == null ? null : value.getClass().getTypeName()));
    }

    private static final class Lazy {
        private static final Unsafe UNSAFE = getUnsafe();
        private static final long FIELD_OFFSET_OFFSET = findFieldOffsetOffset();

        private static Unsafe getUnsafe() {
            try {
                var field = Unsafe.class.getDeclaredField("theUnsafe");
                field.setAccessible(true);
                return (Unsafe) field.get(null);
            } catch (IllegalAccessException e) {
                throw new IllegalAccessError(e.getMessage());
            } catch (NoSuchFieldException e) {
                throw new NoSuchFieldError(e.getMessage());
            }
        }

        private static long findFieldOffsetOffset() {
            NoSuchFieldException fieldOffsetException = null;
            try {
                var field = Field.class.getDeclaredField("offset");
                field.setAccessible(true);
                field.getInt(field);
                return UNSAFE.objectFieldOffset(field);
            } catch (IllegalAccessException | UnsupportedOperationException ignored) {
            } catch (NoSuchFieldException e) {
                fieldOffsetException = e;
            }

            try {
                var xField = Point.class.getDeclaredField("x");
                xField.getInt(new Point());
                var xOffset = (int) UNSAFE.objectFieldOffset(xField);
                for (var i = 8; i < 256; i += 4) {
                    if (UNSAFE.getInt(xField, i) == xOffset) {
                        var probeOffset = ~xOffset;
                        UNSAFE.putInt(xField, i, probeOffset);
                        var detectedOffset = (int) UNSAFE.objectFieldOffset(xField);
                        UNSAFE.putInt(xField, i, xOffset);
                        if (detectedOffset == probeOffset) {
                            return i;
                        }
                    }
                }
            } catch (ReflectiveOperationException | UnsupportedOperationException ignored) {
            }

            if (fieldOffsetException != null) {
                throw new NoSuchFieldError(fieldOffsetException.getMessage());
            }
            throw new NoSuchFieldError("Field.offset");
        }
    }
}
