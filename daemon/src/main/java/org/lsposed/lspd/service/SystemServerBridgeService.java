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

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

final class SystemServerBridgeService extends Binder {

    static final int TRANSACTION_GET_BINDER = 1;
    static final int TRANSACTION_PUT_BINDER = 2;
    static final int TRANSACTION_EXIT = 3;

    private final int daemonPid;
    private IBinder systemServerService;

    SystemServerBridgeService(int daemonPid) {
        this.daemonPid = daemonPid;
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        switch (code) {
            case TRANSACTION_GET_BINDER -> {
                if (reply == null) {
                    return false;
                }
                Log.d(TAG, "LSPosedSystemServerBridge: get");
                reply.writeStrongBinder(systemServerService);
                return true;
            }
            case TRANSACTION_PUT_BINDER -> {
                Log.d(TAG, "LSPosedSystemServerBridge: put");
                var callingPid = Binder.getCallingPid();
                if (callingPid == daemonPid) {
                    systemServerService = data.readStrongBinder();
                    return true;
                }
                Log.e(TAG, "LSPSystemServerService: daemon pid mismatch: expected " + daemonPid + ", got " + callingPid);
                return false;
            }
            case TRANSACTION_EXIT -> {
                Log.d(TAG, "LSPosedSystemServerBridge: exit");
                System.exit(0);
                return true;
            }
            default -> {
                return super.onTransact(code, data, reply, flags);
            }
        }
    }
}
