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
 * Copyright (C) 2021 - 2022 LSPosed Contributors
 */

package org.lsposed.lspd.service;

import static org.lsposed.lspd.service.ServiceManager.TAG;

import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemProperties;
import android.util.Log;

public class LSPSystemServerService extends ILSPSystemServerService.Stub implements IBinder.DeathRecipient {

    public static final String PROXY_SERVICE_NAME = "serial";
    private static final int MAIN_SERVICE_TRANSACTION_CODE = 1280528461;

    private static native void nativeStartBridge();

    private final int maxRetry;
    private IBinder bridgeService = null;
    private int requested;

    public boolean systemServerRequested() {
        return requested > 0;
    }

    public void onSystemServerDied() {
        binderDied();
        if (requested > 0) {
            requested = -maxRetry;
        }
    }

    public synchronized boolean startBridge() {
        if (bridgeService == null || !bridgeService.pingBinder()) {
            Log.i(TAG, "LSPSystemServerService: starting new bridge");
            nativeStartBridge();
            try {
                bridgeService = android.os.ServiceManager.getService(PROXY_SERVICE_NAME);
                if (bridgeService == null) {
                    Log.e(TAG, "LSPSystemServerService: bridge service unavailable");
                    return false;
                }
                bridgeService.linkToDeath(this, 0);
                Log.d(TAG, "LSPSystemServerService: startBridge: " + bridgeService);
            } catch (Throwable e) {
                bridgeService = null;
                Log.e(TAG, "LSPSystemServerService: startBridge: ", e);
                return false;
            }
        } else {
            Log.w(TAG, "LSPSystemServerService: bridge service still existing?");
        }

        var data = Parcel.obtain();
        try {
            data.writeStrongBinder(this);
            if (!bridgeService.transact(SystemServerBridgeService.TRANSACTION_PUT_BINDER, data, null, 0)) {
                Log.w(TAG, "LSPSystemServerService: bridge rejected binder");
                return false;
            }
        } catch (Throwable e) {
            Log.e(TAG, "LSPSystemServerService: put binder: ", e);
            binderDied();
            return false;
        } finally {
            data.recycle();
        }
        return true;
    }

    public LSPSystemServerService(int maxRetry) {
        Log.d(TAG, "LSPSystemServerService::LSPSystemServerService");
        this.maxRetry = maxRetry;
        requested = -maxRetry;
    }

    @Override
    public ILSPApplicationService requestApplicationService(int uid, int pid, String processName, IBinder heartBeat) {
        Log.d(TAG, "ILSPApplicationService.requestApplicationService: " + uid + " " + pid + " " + processName + " " + heartBeat);
        requested = 1;
        if (uid == 1000 && heartBeat != null && "system".equals(processName)) {
            if (SafeModeController.recordSystemServerRequest()) {
                LSPNotificationManager.notifySafeModeNotification();
            }
        }
        if (SafeModeController.isSafeMode() || ConfigManager.getInstance().shouldSkipSystemServer() || uid != 1000 || heartBeat == null || !"system".equals(processName))
            return null;
        else
            return ServiceManager.requestApplicationService(uid, pid, processName, heartBeat);
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        Log.d(TAG, "LSPSystemServerService.onTransact: code=" + code);
        exitBridge();

        switch (code) {
            case BridgeService.TRANSACTION_CODE -> {
                int uid = data.readInt();
                int pid = data.readInt();
                String processName = data.readString();
                IBinder heartBeat = data.readStrongBinder();
                var service = requestApplicationService(uid, pid, processName, heartBeat);
                if (service != null) {
                    Log.d(TAG, "LSPSystemServerService.onTransact requestApplicationService granted: " + service);
                    reply.writeNoException();
                    reply.writeStrongBinder(service.asBinder());
                    return true;
                } else {
                    Log.d(TAG, "LSPSystemServerService.onTransact requestApplicationService rejected");
                    return false;
                }
            }
            case LSPApplicationService.OBFUSCATION_MAP_TRANSACTION_CODE, LSPApplicationService.DEX_TRANSACTION_CODE -> {
                // Proxy LSP dex transaction to Application Binder
                return ServiceManager.getApplicationService().onTransact(code, data, reply, flags);
            }
            case MAIN_SERVICE_TRANSACTION_CODE -> {
                var service = ServiceManager.getMainServiceBinder();
                if (reply == null || service == null) {
                    Log.w(TAG, "LSPSystemServerService.onTransact main service unavailable");
                    return false;
                }
                Log.d(TAG, "LSPSystemServerService.onTransact return main service: " + service);
                reply.writeNoException();
                reply.writeStrongBinder(service);
                return true;
            }
            default -> {
                return super.onTransact(code, data, reply, flags);
            }
        }
    }

    private void exitBridge() {
        var bridge = bridgeService;
        if (bridge == null) {
            return;
        }
        var data = Parcel.obtain();
        try {
            bridge.transact(SystemServerBridgeService.TRANSACTION_EXIT, data, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
        }
    }

    @Override
    public synchronized void binderDied() {
        if (bridgeService != null) {
            Log.w(TAG, "LSPosedSystemServerBridge: bridge service terminated: " + bridgeService);
            try {
                bridgeService.unlinkToDeath(this, 0);
            } catch (Throwable ignored) {
            }
            bridgeService = null;
        }
    }

    public void maybeRetryInject() {
        if (requested < 0) {
            Log.w(TAG, "System server injection fails, trying a restart");
            ++requested;
            if (Build.SUPPORTED_64_BIT_ABIS.length > 0 && Build.SUPPORTED_32_BIT_ABIS.length > 0) {
                // Only devices with both 32-bit and 64-bit support have zygote_secondary
                SystemProperties.set("ctl.restart", "zygote_secondary");
            } else {
                SystemProperties.set("ctl.restart", "zygote");
            }
        }
    }
}
