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
 * Copyright (C) 2021 LSPosed Contributors
 */

package org.lsposed.lspd.core;

import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;

import androidx.annotation.NonNull;

import org.lsposed.lspd.models.Module;
import org.lsposed.lspd.service.ILSPApplicationService;
import org.lsposed.lspd.util.Utils;

import java.util.Collections;
import java.util.List;

public class ApplicationServiceClient implements ILSPApplicationService, IBinder.DeathRecipient {
    private static final int HOOK_DEBUG_TRANSACTION_CODE = 580665681;
    private static final int PUBLISH_HOOK_DEBUG_TRANSACTION_CODE = 580665682;

    public static ApplicationServiceClient serviceClient = null;

    final ILSPApplicationService service;

    private ApplicationServiceClient(@NonNull ILSPApplicationService service) throws RemoteException {
        this.service = service;
        this.service.asBinder().linkToDeath(this, 0);
    }

    synchronized static void Init(ILSPApplicationService service, String niceName) {
        var binder = service.asBinder();
        if (serviceClient == null && binder != null) {
            try {
                serviceClient = new ApplicationServiceClient(service);
            } catch (RemoteException e) {
                Utils.logE("link to death error: ", e);
            }
        }
    }

    @Override
    public List<Module> getLegacyModulesList() {
        try {
            return service.getLegacyModulesList();
        } catch (RemoteException | NullPointerException ignored) {
        }
        return Collections.emptyList();
    }

    @Override
    public List<Module> getModulesList() {
        try {
            return service.getModulesList();
        } catch (RemoteException | NullPointerException ignored) {
        }
        return Collections.emptyList();
    }

    @Override
    public String getPrefsPath(String packageName) {
        try {
            return service.getPrefsPath(packageName);
        } catch (RemoteException | NullPointerException ignored) {
        }
        return null;
    }

    @Override
    public ParcelFileDescriptor requestInjectedManagerBinder(List<IBinder> binder) {
        try {
            return service.requestInjectedManagerBinder(binder);
        } catch (RemoteException | NullPointerException ignored) {
        }
        return null;
    }

    @Override
    public void recordLoadedDex(String apkPath) {
        if (apkPath == null) return;
        try {
            service.recordLoadedDex(apkPath);
        } catch (RemoteException | RuntimeException ignored) {
        }
    }

    public boolean isHookDebugEnabled() {
        var data = Parcel.obtain();
        var reply = Parcel.obtain();
        try {
            if (!service.asBinder().transact(HOOK_DEBUG_TRANSACTION_CODE, data, reply, 0)) {
                return false;
            }
            return reply.readInt() != 0;
        } catch (RemoteException | RuntimeException ignored) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public void publishHookDebug(long[] info) {
        if (info == null || info.length < 3 || info[0] == 0) return;
        var data = Parcel.obtain();
        var reply = Parcel.obtain();
        try {
            data.writeLong(info[0]);
            data.writeInt((int) info[1]);
            data.writeInt((int) info[2]);
            data.writeInt(Process.is64Bit() ? 1 : 0);
            service.asBinder().transact(PUBLISH_HOOK_DEBUG_TRANSACTION_CODE, data, reply, 0);
        } catch (RemoteException | RuntimeException ignored) {
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    @Override
    public IBinder asBinder() {
        return service.asBinder();
    }

    @Override
    public void binderDied() {
        service.asBinder().unlinkToDeath(this, 0);
        serviceClient = null;
    }
}
