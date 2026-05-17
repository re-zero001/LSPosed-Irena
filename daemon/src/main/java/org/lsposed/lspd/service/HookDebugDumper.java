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

package org.lsposed.lspd.service;

import java.io.EOFException;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

class HookDebugDumper {
    private static final int MAX_RECORDS = 4096;
    private static final int MAX_NAME_LENGTH = 8192;

    private final int pid;
    private final boolean is64Bit;
    private final long headAddress;
    private final int entryPointOffset;
    private final int accessFlagsOffset;
    private final int pointerSize;

    HookDebugDumper(int pid, boolean is64Bit, long headAddress, int entryPointOffset, int accessFlagsOffset) {
        this.pid = pid;
        this.is64Bit = is64Bit;
        this.headAddress = headAddress;
        this.entryPointOffset = entryPointOffset;
        this.accessFlagsOffset = accessFlagsOffset;
        pointerSize = is64Bit ? Long.BYTES : Integer.BYTES;
    }

    void dump(PrintWriter writer) throws IOException {
        try (var memory = new RandomAccessFile("/proc/" + pid + "/mem", "r")) {
            long record = readPointer(memory, headAddress);
            Set<Long> visited = new HashSet<>();
            boolean hasHook = false;
            for (int i = 0; record != 0 && i < MAX_RECORDS; i++) {
                record = normalizePointer(record);
                if (!visited.add(record)) {
                    writer.println("  loop detected at " + hex(record));
                    break;
                }
                hasHook = true;
                record = dumpRecord(memory, writer, record);
            }
            if (!hasHook) {
                writer.println("  No hook available");
            }
        }
    }

    private long dumpRecord(RandomAccessFile memory, PrintWriter writer, long record) throws IOException {
        long next = readPointer(memory, record);
        long hooked = readPointer(memory, record + pointerSize);
        long backup = readPointer(memory, record + pointerSize * 2L);
        long expectedEntryPoint = readPointer(memory, record + pointerSize * 3L);
        int expectedAccessFlags = readInt(memory, record + pointerSize * 4L);
        int nameLength = readInt(memory, record + pointerSize * 4L + Integer.BYTES);
        String name = readName(memory, record + pointerSize * 4L + Integer.BYTES * 2L, nameLength);

        writer.println("  " + hex(record) + " " + name);
        writer.println("    hooked=" + hex(hooked) + " backup=" + hex(backup));
        if (entryPointOffset > 0) {
            long actualEntryPoint = readPointer(memory, hooked + entryPointOffset);
            writer.println("    expectedEntryPoint=" + hex(expectedEntryPoint) +
                    " realEntryPoint=" + hex(actualEntryPoint) +
                    " eq=" + (expectedEntryPoint == actualEntryPoint));
        } else {
            writer.println("    expectedEntryPoint=" + hex(expectedEntryPoint) +
                    " realEntryPoint=n/a eq=false");
        }
        if (accessFlagsOffset > 0) {
            int actualAccessFlags = readInt(memory, hooked + accessFlagsOffset);
            writer.println("    expectedAccessFlags=0x" + Integer.toHexString(expectedAccessFlags) +
                    " realAccessFlags=0x" + Integer.toHexString(actualAccessFlags) +
                    " eq=" + (expectedAccessFlags == actualAccessFlags));
        } else {
            writer.println("    expectedAccessFlags=0x" + Integer.toHexString(expectedAccessFlags) +
                    " realAccessFlags=n/a eq=false");
        }
        return next;
    }

    private String readName(RandomAccessFile memory, long address, int length) throws IOException {
        if (length < 0 || length > MAX_NAME_LENGTH) {
            return "<invalid name length: " + length + ">";
        }
        byte[] bytes = readFully(memory, address, length);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private long readPointer(RandomAccessFile memory, long address) throws IOException {
        byte[] bytes = readFully(memory, normalizePointer(address), pointerSize);
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        return is64Bit ? buffer.getLong() : Integer.toUnsignedLong(buffer.getInt());
    }

    private int readInt(RandomAccessFile memory, long address) throws IOException {
        byte[] bytes = readFully(memory, normalizePointer(address), Integer.BYTES);
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private byte[] readFully(RandomAccessFile memory, long address, int length) throws IOException {
        if (address == 0 && length > 0) throw new EOFException("null address");
        byte[] bytes = new byte[length];
        memory.seek(address);
        memory.readFully(bytes);
        return bytes;
    }

    private long normalizePointer(long value) {
        return is64Bit ? value & 0x00ff_ffff_ffff_ffffL : Integer.toUnsignedLong((int) value);
    }

    private static String hex(long value) {
        return "0x" + Long.toHexString(value);
    }
}
