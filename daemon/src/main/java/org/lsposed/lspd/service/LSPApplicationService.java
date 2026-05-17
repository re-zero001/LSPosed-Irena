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

import android.os.IBinder;
import android.os.Build;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;
import android.util.Pair;

import androidx.annotation.NonNull;

import org.lsposed.lspd.models.Module;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

public class LSPApplicationService extends ILSPApplicationService.Stub {
    final static int DEX_TRANSACTION_CODE = 1310096052;
    final static int OBFUSCATION_MAP_TRANSACTION_CODE = 724533732;
    final static int INVALIDATE_INLINE_HOOKS_TRANSACTION_CODE = 42424242;
    final static int HOOK_DEBUG_TRANSACTION_CODE = 580665681;
    final static int PUBLISH_HOOK_DEBUG_TRANSACTION_CODE = 580665682;
    // key: <uid, pid>
    private final static Map<Pair<Integer, Integer>, ProcessInfo> processes = new ConcurrentHashMap<>();

    static class HookDebugInfo {
        final long headAddress;
        final int entryPointOffset;
        final int accessFlagsOffset;
        final boolean is64Bit;

        HookDebugInfo(long headAddress, int entryPointOffset, int accessFlagsOffset, boolean is64Bit) {
            this.headAddress = headAddress;
            this.entryPointOffset = entryPointOffset;
            this.accessFlagsOffset = accessFlagsOffset;
            this.is64Bit = is64Bit;
        }
    }

    static class ProcessInfo implements DeathRecipient {
        final int uid;
        final int pid;
        final String processName;
        final IBinder heartBeat;
        volatile HookDebugInfo hookDebugInfo = null;

        ProcessInfo(int uid, int pid, String processName, IBinder heartBeat) throws RemoteException {
            this.uid = uid;
            this.pid = pid;
            this.processName = processName;
            this.heartBeat = heartBeat;
            heartBeat.linkToDeath(this, 0);
            Log.d(TAG, "register " + this);
            processes.put(new Pair<>(uid, pid), this);
        }

        @Override
        public void binderDied() {
            Log.d(TAG, this + " is dead");
            heartBeat.unlinkToDeath(this, 0);
            processes.remove(new Pair<>(uid, pid), this);
        }

        @NonNull
        @Override
        public String toString() {
            return "ProcessInfo{" +
                    "uid=" + uid +
                    ", pid=" + pid +
                    ", processName='" + processName + '\'' +
                    ", heartBeat=" + heartBeat +
                    '}';
        }
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        Log.d(TAG, "LSPApplicationService.onTransact: code=" + code);
        switch (code) {
            case DEX_TRANSACTION_CODE: {
                var shm = ConfigManager.getInstance().getPreloadDex();
                if (shm == null) return false;
                // assume that write only a fd
                shm.writeToParcel(reply, 0);
                reply.writeLong(shm.getSize());
                return true;
            }
            case OBFUSCATION_MAP_TRANSACTION_CODE: {
                var obfuscation = ConfigManager.getInstance().dexObfuscate();
                var signatures = ObfuscationManager.getSignatures();
                reply.writeInt(signatures.size() * 2);
                for (Map.Entry<String, String> entry : signatures.entrySet()) {
                    reply.writeString(entry.getKey());
                    // return val = key if obfuscation disabled
                    reply.writeString(obfuscation ? entry.getValue() : entry.getKey());
                }
                return true;
            }
            case INVALIDATE_INLINE_HOOKS_TRANSACTION_CODE: {
                var processName = data.readString();
                var uid = data.readInt();
                var scope = new ConfigManager.ProcessScope(processName, uid);
                reply.writeInt(ConfigManager.getInstance().shouldInvalidateInlineHooks(scope) ? 1 : 0);
                return true;
            }
            case HOOK_DEBUG_TRANSACTION_CODE: {
                reply.writeInt(ConfigManager.getInstance().hookDebug() ? 1 : 0);
                return true;
            }
            case PUBLISH_HOOK_DEBUG_TRANSACTION_CODE: {
                var processInfo = ensureRegistered();
                processInfo.hookDebugInfo = new HookDebugInfo(
                        data.readLong(),
                        data.readInt(),
                        data.readInt(),
                        data.readInt() != 0);
                return true;
            }
        }
        return super.onTransact(code, data, reply, flags);
    }

    @Override
    public void recordLoadedDex(String apkPath) throws RemoteException {
        var processInfo = ensureRegistered();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Dex2OatService.onApplicationDexLoaded(apkPath, processInfo.processName, processInfo.uid);
        }
    }

    public boolean registerHeartBeat(int uid, int pid, String processName, IBinder heartBeat) {
        try {
            new ProcessInfo(uid, pid, processName, heartBeat);
            return true;
        } catch (RemoteException e) {
            return false;
        }
    }

    private List<Module> getAllModulesList() throws RemoteException {
        var processInfo = ensureRegistered();
        if (SafeModeController.shouldSkipProcess(processInfo.processName, processInfo.uid)) {
            return Collections.emptyList();
        }
        if (processInfo.uid == Process.SYSTEM_UID && processInfo.processName.equals("system")) {
            return ConfigManager.getInstance().getModulesForSystemServer();
        }
        if (ServiceManager.getManagerService().isRunningManager(processInfo.pid, processInfo.uid))
            return Collections.emptyList();
        return ConfigManager.getInstance().getModulesForProcess(processInfo.processName, processInfo.uid);
    }

    @Override
    public List<Module> getLegacyModulesList() throws RemoteException {
        return getAllModulesList().stream().filter(m -> m.file.legacy).collect(Collectors.toList());
    }

    @Override
    public List<Module> getModulesList() throws RemoteException {
        return getAllModulesList().stream().filter(m -> !m.file.legacy).collect(Collectors.toList());
    }

    @Override
    public String getPrefsPath(String packageName) throws RemoteException {
        ensureRegistered();
        return ConfigManager.getInstance().getPrefsPath(packageName, getCallingUid());
    }

    @Override
    public ParcelFileDescriptor requestInjectedManagerBinder(List<IBinder> binder) throws RemoteException {
        var processInfo = ensureRegistered();
        if (ServiceManager.getManagerService().postStartManager(processInfo.pid, processInfo.uid) ||
                ConfigManager.getInstance().isManager(processInfo.uid)) {
            binder.add(ServiceManager.getManagerService().obtainManagerBinder(processInfo.heartBeat, processInfo.pid, processInfo.uid));
        }
        return ConfigManager.getInstance().getManagerApk();
    }

    public boolean hasRegister(int uid, int pid) {
        return processes.containsKey(new Pair<>(uid, pid));
    }

    String dumpHookDebug() throws RemoteException {
        try {
            var path = ConfigFileManager.getNewHookDebugLogPath();
            try (var output = new PrintWriter(new OutputStreamWriter(
                    new FileOutputStream(path), StandardCharsets.UTF_8))) {
                dumpHookDebug(output);
            }
            return path.getAbsolutePath();
        } catch (IOException e) {
            Log.e(TAG, "dump hook debug", e);
            throw new RemoteException(e.getMessage());
        }
    }

    private void dumpHookDebug(PrintWriter writer) {
        var snapshot = new ArrayList<>(processes.values());
        boolean hasProcess = false;
        for (var processInfo : snapshot) {
            var info = processInfo.hookDebugInfo;
            if (info == null || info.headAddress == 0) continue;
            writer.print("pid=" + processInfo.pid +
                    " uid=" + processInfo.uid +
                    " name=" + processInfo.processName +
                    (info.is64Bit ? " 64bit" : " 32bit"));
            writer.println(String.format(" debugInfo=0x%x entryPointOff=%d accessFlagsOff=%d",
                    info.headAddress, info.entryPointOffset, info.accessFlagsOffset));
            try {
                new HookDebugDumper(processInfo.pid, info.is64Bit, info.headAddress,
                        info.entryPointOffset, info.accessFlagsOffset).dump(writer);
            } catch (IOException | RuntimeException e) {
                e.printStackTrace(writer);
            }
            writer.println();
            hasProcess = true;
        }
        if (!hasProcess) {
            writer.println("No process to dump");
        }
    }

    void sendModuleBindersForRegisteredProcesses() {
        for (var processInfo : processes.values()) {
            LSPModuleService.uidStarts(processInfo.uid);
        }
    }

    @NonNull
    private ProcessInfo ensureRegistered() throws RemoteException {
        var uid = getCallingUid();
        var pid = getCallingPid();
        var key = new Pair<>(uid, pid);
        ProcessInfo processInfo = processes.getOrDefault(key, null);
        if (processInfo == null || uid != processInfo.uid || pid != processInfo.pid) {
            processes.remove(key, processInfo);
            Log.w(TAG, "non-authorized: info=" + processInfo + " uid=" + uid + " pid=" + pid);
            throw new RemoteException("Not registered");
        }
        return processInfo;
    }
}
