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

import static org.lsposed.lspd.service.ServiceManager.TAG;

import android.os.SystemClock;
import android.util.Log;

final class SafeModeController {
    private static final long SYSTEM_SERVER_CRASH_RESET_WINDOW = 60_000;
    private static final int SYSTEM_SERVER_CRASH_THRESHOLD = 3;

    private static volatile boolean safeMode;
    private static long lastSystemServerRequestTime;
    private static int systemServerRequestCount;

    private SafeModeController() {
    }

    static synchronized boolean isSafeMode() {
        return safeMode;
    }

    static synchronized boolean recordSystemServerRequest() {
        var now = SystemClock.elapsedRealtime();
        if (now - lastSystemServerRequestTime >= SYSTEM_SERVER_CRASH_RESET_WINDOW) {
            systemServerRequestCount = 0;
            if (safeMode) {
                Log.w(TAG, "reset safe mode crash counter");
            }
        }
        lastSystemServerRequestTime = now;
        systemServerRequestCount++;
        if (safeMode) {
            return false;
        }
        if (systemServerRequestCount >= SYSTEM_SERVER_CRASH_THRESHOLD) {
            safeMode = true;
            Log.e(TAG, "System server crashed too many times, stop all modules and enter safe mode ...");
            return true;
        }
        return false;
    }

    static boolean shouldSkipProcess(String processName, int uid) {
        return isSafeMode() && !ConfigManager.getInstance().isManager(uid);
    }
}
