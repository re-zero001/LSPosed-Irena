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

import android.content.pm.ActivityInfo;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

import androidx.annotation.Nullable;

final class SystemServerAgent implements IInterface {
    static final String DESCRIPTOR = "org.lsposed.lspd.agent.ILSPSystemServerAgent";
    private static final int TRANSACTION_GET_TOP_ACTIVITY_INFO = 2;
    private static final int TRANSACTION_GET_SERVICE = 3;

    private final IBinder binder;

    SystemServerAgent(IBinder binder) {
        this.binder = binder;
    }

    @Override
    public IBinder asBinder() {
        return binder;
    }

    @Nullable
    ActivityInfo getTopActivityInfo() throws RemoteException {
        var data = Parcel.obtain();
        var reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            binder.transact(TRANSACTION_GET_TOP_ACTIVITY_INFO, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0 ? ActivityInfo.CREATOR.createFromParcel(reply) : null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    @Nullable
    IBinder getService(String name) throws RemoteException {
        var data = Parcel.obtain();
        var reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeString(name);
            binder.transact(TRANSACTION_GET_SERVICE, data, reply, 0);
            reply.readException();
            return reply.readStrongBinder();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
