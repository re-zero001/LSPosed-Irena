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

import static org.lsposed.lspd.service.PackageService.PER_USER_RANGE;
import static org.lsposed.lspd.service.ServiceManager.TAG;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.util.Log;

import java.io.EOFException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

final class MonitorService implements Runnable {
    private static final String MONITOR_PATH = "/data/adb/lspd/monitor";
    private static final int COMMAND_PING = 1;
    private static final int COMMAND_SCOPE = 2;
    private static final int MAX_PROCESS_NAME_LENGTH = 4096;

    private final String socketName = "lspbridge-" + UUID.randomUUID();

    void start() {
        new Thread(this, "LSPMonitorService").start();
    }

    @Override
    public void run() {
        try (var outputStream = new FileOutputStream(MONITOR_PATH)) {
            outputStream.write(socketName.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "write monitor socket name", e);
            return;
        }

        Log.i(TAG, "monitor socket " + socketName);
        try (var server = new LocalServerSocket(socketName)) {
            while (true) {
                try (var client = server.accept()) {
                    handle(client);
                } catch (Throwable e) {
                    Log.e(TAG, "monitor connection", e);
                }
            }
        } catch (IOException e) {
            Log.e(TAG, "monitor socket server", e);
        }
    }

    private void handle(LocalSocket socket) throws IOException {
        var inputStream = socket.getInputStream();
        var outputStream = socket.getOutputStream();
        var command = inputStream.read();
        if (command < 0) {
            throw new EOFException();
        }

        switch (command) {
            case COMMAND_PING -> {
                outputStream.write(ServiceManager.startBridge() ? 1 : 0);
            }
            case COMMAND_SCOPE -> {
                var processNameLength = readInt(inputStream);
                if (processNameLength < 0 || processNameLength > MAX_PROCESS_NAME_LENGTH) {
                    throw new IOException("invalid process name length " + processNameLength);
                }
                var processNameBytes = readBytes(inputStream, processNameLength);
                var processName = new String(processNameBytes, StandardCharsets.UTF_8);
                var appId = readInt(inputStream);
                var userId = readInt(inputStream);
                var uid = userId * PER_USER_RANGE + appId;
                var shouldSkip = SafeModeController.shouldSkipProcess(processName, uid)
                        || ConfigManager.getInstance().shouldSkipProcess(new ConfigManager.ProcessScope(processName, uid));
                outputStream.write(shouldSkip ? 0 : 1);
            }
            default -> throw new IOException("unknown monitor request " + command);
        }
    }

    private static int readInt(InputStream inputStream) throws IOException {
        return ByteBuffer.wrap(readBytes(inputStream, Integer.BYTES)).order(ByteOrder.nativeOrder()).getInt();
    }

    private static byte[] readBytes(InputStream inputStream, int length) throws IOException {
        var result = new byte[length];
        var offset = 0;
        while (offset < length) {
            var count = inputStream.read(result, offset, length - offset);
            if (count < 0) {
                throw new EOFException();
            }
            offset += count;
        }
        return result;
    }
}
