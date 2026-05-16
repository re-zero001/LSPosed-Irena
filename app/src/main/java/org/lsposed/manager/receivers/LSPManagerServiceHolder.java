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

package org.lsposed.manager.receivers;

import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.system.Os;
import android.util.Log;

import org.lsposed.lspd.ILSPManagerDispatchService;
import org.lsposed.lspd.ILSPManagerService;
import org.lsposed.lspd.models.ModuleInfo;
import org.lsposed.manager.App;
import org.lsposed.manager.adapters.AppHelper;
import org.lsposed.manager.util.ModuleUtil;

public class LSPManagerServiceHolder implements IBinder.DeathRecipient {
    private static LSPManagerServiceHolder holder = null;
    private static ILSPManagerService service = null;
    private static final ILSPManagerDispatchService dispatch = new ILSPManagerDispatchService.Stub() {
        @Override
        public void onModuleChanged(String packageName, int userId, boolean removed, ModuleInfo moduleInfo) {
            if (App.getInstance() == null) {
                return;
            }
            App.getExecutorService().submit(() -> ModuleUtil.getInstance().onModuleChanged(packageName, userId, removed, moduleInfo));
        }

        @Override
        public void onUserChanged(int userId) {
            scheduleModuleReload();
        }

        @Override
        public void onConfigChanged() {
            if (App.getInstance() == null) {
                return;
            }
            App.getExecutorService().submit(() -> {
                AppHelper.getAppList(true);
                ModuleUtil.getInstance().scheduleReloadInstalledModules();
            });
        }
    };

    public static void init(IBinder binder) {
        if (holder == null) {
            holder = new LSPManagerServiceHolder(binder);
        }
    }

    public static ILSPManagerService getService() {
        return service;
    }

    private static void scheduleModuleReload() {
        if (App.getInstance() != null) {
            App.getExecutorService().submit(() -> ModuleUtil.getInstance().scheduleReloadInstalledModules());
        }
    }

    private LSPManagerServiceHolder(IBinder binder) {
        linkToDeath(binder);
        service = ILSPManagerService.Stub.asInterface(binder);
    }

    public static void registerDispatch() {
        var managerService = service;
        if (managerService == null) {
            return;
        }
        try {
            managerService.registerManagerDispatch(dispatch);
        } catch (RemoteException | RuntimeException e) {
            Log.e(App.TAG, "register manager dispatch", e);
        }
    }

    public static void unregisterDispatch() {
        var managerService = service;
        if (managerService == null) {
            return;
        }
        try {
            managerService.unregisterManagerDispatch(dispatch);
        } catch (RemoteException | RuntimeException e) {
            Log.e(App.TAG, "unregister manager dispatch", e);
        }
    }

    private void linkToDeath(IBinder binder) {
        try {
            binder.linkToDeath(this, 0);
        } catch (RemoteException e) {
            binderDied();
        }
    }

    @Override
    public void binderDied() {
        System.exit(0);
        Process.killProcess(Os.getpid());
    }
}
