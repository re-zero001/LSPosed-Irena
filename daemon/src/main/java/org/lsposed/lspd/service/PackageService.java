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

package org.lsposed.lspd.service;

import static android.content.pm.ServiceInfo.FLAG_ISOLATED_PROCESS;
import static org.lsposed.lspd.service.ServiceManager.TAG;
import static org.lsposed.lspd.service.ServiceManager.existsInGlobalNamespace;

import android.content.IIntentReceiver;
import android.content.IIntentSender;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.ApplicationInfo;
import android.content.pm.ComponentInfo;
import android.content.pm.IPackageManager;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ParceledListSlice;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.VersionedPackage;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.ResultReceiver;
import android.os.ServiceManager;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.util.Pair;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.lsposed.lspd.models.Application;

import java.io.FileDescriptor;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import hidden.HiddenApiBridge;
import rikka.parcelablelist.ParcelableListSlice;

public class PackageService {

    static final int INSTALL_FAILED_INTERNAL_ERROR = -110;
    static final int INSTALL_REASON_UNKNOWN = 0;
    static final int MATCH_ANY_USER = 0x00400000; // PackageManager.MATCH_ANY_USER
    private static final int PACKAGE_UID_FLAGS = PackageManager.MATCH_DISABLED_COMPONENTS | PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;

    static final int MATCH_ALL_FLAGS = PackageManager.MATCH_DISABLED_COMPONENTS | PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE | PackageManager.MATCH_UNINSTALLED_PACKAGES | MATCH_ANY_USER;
    public static final int PER_USER_RANGE = 100000;

    private static IPackageManager pm = null;
    private static IBinder binder = null;
    private static SystemServerAgent systemServerAgent = null;
    private static final Method sGetInstalledPackages =
            Build.VERSION.SDK_INT >= 37 ? findGetInstalledPackages() : null;

    private static Method findGetInstalledPackages() {
        for (var method : IPackageManager.class.getDeclaredMethods()) {
            var params = method.getParameterTypes();
            if ("getInstalledPackages".equals(method.getName())
                    && params.length == 2
                    && params[0] == long.class
                    && params[1] == int.class) {
                method.setAccessible(true);
                return method;
            }
        }
        Log.e(TAG, "getInstalledPackages method not found");
        return null;
    }

    @SuppressWarnings("unchecked")
    private static ParceledListSlice<PackageInfo> getInstalledPackagesReflect(IPackageManager pm, int flags, int userId) throws RemoteException {
        if (sGetInstalledPackages == null) {
            return null;
        }
        try {
            return (ParceledListSlice<PackageInfo>) sGetInstalledPackages.invoke(pm, (long) flags, userId);
        } catch (InvocationTargetException e) {
            var cause = e.getCause();
            if (cause instanceof RemoteException remoteException) throw remoteException;
            if (cause instanceof RuntimeException runtimeException) throw runtimeException;
            if (cause instanceof Error error) throw error;
            var remoteException = new RemoteException("getInstalledPackages failed");
            remoteException.initCause(cause);
            throw remoteException;
        } catch (IllegalAccessException e) {
            var remoteException = new RemoteException("getInstalledPackages inaccessible");
            remoteException.initCause(e);
            throw remoteException;
        }
    }

    private static List<PackageInfo> getInstalledPackages(IPackageManager pm, int flags, int userId) throws RemoteException {
        ParceledListSlice<PackageInfo> slice;
        if (Build.VERSION.SDK_INT >= 37) {
            slice = getInstalledPackagesReflect(pm, flags, userId);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            slice = pm.getInstalledPackages((long) flags, userId);
        } else {
            slice = pm.getInstalledPackages(flags, userId);
        }
        return slice == null ? Collections.emptyList() : slice.getList();
    }

    static List<PackageInfo> getInstalledPackages(int flags, int userId) throws RemoteException {
        IPackageManager pm = getPackageManager();
        if (pm == null) return Collections.emptyList();
        return getInstalledPackages(pm, flags, userId);
    }

    static boolean isAlive() {
        var pm = getPackageManager();
        return pm != null && pm.asBinder().isBinderAlive();
    }

    private static final IBinder.DeathRecipient recipient = new IBinder.DeathRecipient() {
        @Override
        public void binderDied() {
            Log.w(TAG, "pm is dead");
            if (binder != null) {
                binder.unlinkToDeath(this, 0);
            }
            binder = null;
            pm = null;
        }
    };

    static void setSystemServerAgent(@Nullable SystemServerAgent agent) {
        systemServerAgent = agent;
        binder = null;
        pm = null;
    }

    @Nullable
    static SystemServerAgent getSystemServerAgent() {
        return systemServerAgent;
    }

    static IPackageManager getPackageManager() {
        if (binder == null || pm == null) {
            try {
                binder = systemServerAgent == null ? null : systemServerAgent.getService("package");
            } catch (RemoteException e) {
                Log.e(TAG, "get package service from system server agent", e);
            }
            if (binder == null) {
                binder = ServiceManager.getService("package");
            }
            if (binder == null) return null;
            try {
                binder.linkToDeath(recipient, 0);
            } catch (RemoteException e) {
                Log.e(TAG, Log.getStackTraceString(e));
            }
            pm = IPackageManager.Stub.asInterface(binder);
        }
        return pm;
    }

    @Nullable
    public static PackageInfo getPackageInfo(String packageName, int flags, int userId) throws RemoteException {
        IPackageManager pm = getPackageManager();
        if (pm == null) return null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return pm.getPackageInfo(packageName, (long) flags, userId);
        }
        return pm.getPackageInfo(packageName, flags, userId);
    }

    public static @NonNull
    Map<Integer, PackageInfo> getPackageInfoFromAllUsers(String packageName, int flags) throws RemoteException {
        IPackageManager pm = getPackageManager();
        Map<Integer, PackageInfo> res = new HashMap<>();
        if (pm == null) return res;
        for (var user : UserService.getUsers()) {
            var info = getPackageInfo(packageName, flags, user.id);
            if (info != null && info.applicationInfo != null) res.put(user.id, info);
        }
        return res;
    }

    @Nullable
    public static ApplicationInfo getApplicationInfo(String packageName, int flags, int userId) throws RemoteException {
        IPackageManager pm = getPackageManager();
        if (pm == null) return null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return pm.getApplicationInfo(packageName, (long) flags, userId);
        }
        return pm.getApplicationInfo(packageName, flags, userId);
    }

    // Only for manager
    public static ParcelableListSlice<PackageInfo> getInstalledPackagesFromAllUsers(int flags, boolean filterNoProcess) throws RemoteException {
        List<PackageInfo> res = new ArrayList<>();
        IPackageManager pm = getPackageManager();
        if (pm == null) return ParcelableListSlice.emptyList();
        for (var user : UserService.getUsers()) {
            // in case pkginfo of other users in primary user
            res.addAll(getInstalledPackages(pm, flags, user.id)
                    .parallelStream()
                    .filter(info -> info.applicationInfo != null && info.applicationInfo.uid / PER_USER_RANGE == user.id)
                    .filter(info -> {
                        try {
                            return isPackageAvailable(info.packageName, user.id, true);
                        } catch (RemoteException e) {
                            return false;
                        }
                    })
                    .collect(Collectors.toList()));
        }
        if (filterNoProcess) {
            return new ParcelableListSlice<>(res.parallelStream().filter(packageInfo -> {
                try {
                    PackageInfo pkgInfo = getPackageInfoWithComponents(packageInfo.packageName, MATCH_ALL_FLAGS, packageInfo.applicationInfo.uid / PER_USER_RANGE);
                    return !fetchProcesses(pkgInfo).isEmpty();
                } catch (RemoteException e) {
                    Log.w(TAG, "filter failed", e);
                    return true;
                }
            }).collect(Collectors.toList()));
        }
        return new ParcelableListSlice<>(res);
    }

    private static Set<String> fetchProcesses(PackageInfo pkgInfo) {
        HashSet<String> processNames = new HashSet<>();
        if (pkgInfo == null) return processNames;
        for (ComponentInfo[] componentInfos : new ComponentInfo[][]{pkgInfo.activities, pkgInfo.receivers, pkgInfo.providers}) {
            if (componentInfos == null) continue;
            for (ComponentInfo componentInfo : componentInfos) {
                processNames.add(componentInfo.processName);
            }
        }
        if (pkgInfo.services == null) return processNames;
        for (ServiceInfo service : pkgInfo.services) {
            if ((service.flags & FLAG_ISOLATED_PROCESS) == 0) {
                processNames.add(service.processName);
            }
        }
        return processNames;
    }

    public static Pair<Set<String>, Integer> fetchProcessesWithUid(Application app) throws RemoteException {
        IPackageManager pm = getPackageManager();
        if (pm == null) return new Pair<>(Collections.emptySet(), -1);
        PackageInfo pkgInfo = getPackageInfoWithComponents(app.packageName, MATCH_ALL_FLAGS, app.userId);
        if (pkgInfo == null || pkgInfo.applicationInfo == null)
            return new Pair<>(Collections.emptySet(), -1);
        return new Pair<>(fetchProcesses(pkgInfo), pkgInfo.applicationInfo.uid);
    }

    public static Set<String> getPackageProcesses(String packageName, int userId) throws RemoteException {
        PackageInfo pkgInfo = getPackageInfoWithComponents(packageName, MATCH_ALL_FLAGS, userId);
        Set<String> processes = fetchProcesses(pkgInfo);
        if (pkgInfo != null && pkgInfo.applicationInfo != null && pkgInfo.applicationInfo.processName != null) {
            processes.add(pkgInfo.applicationInfo.processName);
        }
        return processes;
    }

    public static PackageState getPackageState(String packageName, int userId) {
        IPackageManager pm = getPackageManager();
        if (pm == null) return PackageState.INSTALLED;
        int packageUid = -1;
        try {
            packageUid = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ? pm.getPackageUid(packageName, (long) PACKAGE_UID_FLAGS, userId)
                    : pm.getPackageUid(packageName, PACKAGE_UID_FLAGS, userId);
        } catch (Throwable e) {
            Log.e(TAG, "failed to get uid for package " + packageName + " user " + userId, e);
        }
        if (packageUid == -1) {
            return PackageState.UNINSTALLED;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                String[] packagesForUid = pm.getPackagesForUid(packageUid);
                if (packagesForUid == null || !Arrays.asList(packagesForUid).contains(packageName)) {
                    return PackageState.UNINSTALLED;
                }
            } catch (Throwable e) {
                Log.e(TAG, "getPackagesForUid " + packageName + " " + userId, e);
                return PackageState.UNINSTALLED;
            }
        }
        try {
            return pm.getApplicationHiddenSettingAsUser(packageName, userId) ? PackageState.HIDDEN : PackageState.INSTALLED;
        } catch (RemoteException e) {
            Log.e(TAG, "getPackageState: get " + packageName + " " + userId, e);
            return PackageState.UNINSTALLED;
        }
    }

    public static boolean isPackageAvailable(String packageName, int userId, boolean ignoreHidden) throws RemoteException {
        var state = getPackageState(packageName, userId);
        return ignoreHidden ? state != PackageState.UNINSTALLED : state == PackageState.INSTALLED;
    }

    public enum PackageState {
        INSTALLED,
        UNINSTALLED,
        HIDDEN
    }

    @SuppressWarnings({"ConstantConditions", "SameParameterValue"})
    @Nullable
    private static PackageInfo getPackageInfoWithComponents(String packageName, int flags, int userId) throws RemoteException {
        IPackageManager pm = getPackageManager();
        if (pm == null) return null;
        PackageInfo pkgInfo;
        try {
            pkgInfo = getPackageInfo(packageName, flags | PackageManager.GET_ACTIVITIES | PackageManager.GET_SERVICES | PackageManager.GET_RECEIVERS | PackageManager.GET_PROVIDERS, userId);
        } catch (Exception e) {
            pkgInfo = getPackageInfo(packageName, flags, userId);
            if (pkgInfo == null) return null;
            try {
                pkgInfo.activities = getPackageInfo(packageName, flags | PackageManager.GET_ACTIVITIES, userId).activities;
            } catch (Exception ignored) {

            }
            try {
                pkgInfo.services = getPackageInfo(packageName, flags | PackageManager.GET_SERVICES, userId).services;
            } catch (Exception ignored) {

            }
            try {
                pkgInfo.receivers = getPackageInfo(packageName, flags | PackageManager.GET_RECEIVERS, userId).receivers;
            } catch (Exception ignored) {

            }
            try {
                pkgInfo.providers = getPackageInfo(packageName, flags | PackageManager.GET_PROVIDERS, userId).providers;
            } catch (Exception ignored) {

            }
        }
        if (pkgInfo == null || pkgInfo.applicationInfo == null || (!pkgInfo.packageName.equals("android") && (pkgInfo.applicationInfo.sourceDir == null || !existsInGlobalNamespace(pkgInfo.applicationInfo.sourceDir) || !isPackageAvailable(packageName, userId, true))))
            return null;
        return pkgInfo;
    }

    static abstract class IntentSenderAdaptor extends IIntentSender.Stub {
        public abstract void send(Intent intent);

        @Override
        public int send(int code, Intent intent, String resolvedType, IIntentReceiver finishedReceiver, String requiredPermission, Bundle options) {
            send(intent);
            return 0;
        }

        @Override
        public void send(int code, Intent intent, String resolvedType, IBinder whitelistToken, IIntentReceiver finishedReceiver, String requiredPermission, Bundle options) {
            send(intent);
        }

        public IntentSender getIntentSender() throws IllegalAccessException, InvocationTargetException, InstantiationException, NoSuchMethodException {
            @SuppressWarnings("JavaReflectionMemberAccess")
            Constructor<IntentSender> intentSenderConstructor = IntentSender.class.getConstructor(IIntentSender.class);
            intentSenderConstructor.setAccessible(true);
            return intentSenderConstructor.newInstance(this);
        }
    }

    public static boolean uninstallPackage(VersionedPackage versionedPackage, int userId) throws RemoteException, InterruptedException, InvocationTargetException, NoSuchMethodException, InstantiationException, IllegalAccessException {
        CountDownLatch latch = new CountDownLatch(1);
        final boolean[] result = {false};
        var flag = userId == -1 ? 0x00000002 : 0; //PackageManager.DELETE_ALL_USERS = 0x00000002; UserHandle ALL = new UserHandle(-1);
        pm.getPackageInstaller().uninstall(versionedPackage, "android", flag, new IntentSenderAdaptor() {
            @Override
            public void send(Intent intent) {
                int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                result[0] = status == PackageInstaller.STATUS_SUCCESS;
                Log.d(TAG, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
                latch.countDown();
            }
        }.getIntentSender(), userId == -1 ? 0 : userId);
        latch.await();
        return result[0];
    }

    public static int installExistingPackageAsUser(String packageName, int userId) throws RemoteException {
        IPackageManager pm = getPackageManager();
        Log.d(TAG, "about to install existing package " + packageName + "/" + userId);
        if (pm == null) return INSTALL_FAILED_INTERNAL_ERROR;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return pm.installExistingPackageAsUser(packageName, userId, 0, INSTALL_REASON_UNKNOWN, null);
        } else {
            return pm.installExistingPackageAsUser(packageName, userId, 0, INSTALL_REASON_UNKNOWN);
        }
    }

    @Nullable
    public static ParcelableListSlice<ResolveInfo> queryIntentActivities(Intent intent, String resolvedType, int flags, int userId) {
        try {
            IPackageManager pm = getPackageManager();
            if (pm == null) return null;
            ParceledListSlice<ResolveInfo> infos;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                infos = pm.queryIntentActivities(intent, resolvedType, (long) flags, userId);
            } else {
                infos = pm.queryIntentActivities(intent, resolvedType, flags, userId);
            }
            return new ParcelableListSlice<>(infos.getList());
        } catch (Exception e) {
            Log.e(TAG, "queryIntentActivities", e);
            return new ParcelableListSlice<>(new ArrayList<>());
        }
    }

    @Nullable
    public static Intent getLaunchIntentForPackage(String packageName) throws RemoteException {
        Intent intentToResolve = new Intent(Intent.ACTION_MAIN);
        intentToResolve.addCategory(Intent.CATEGORY_INFO);
        intentToResolve.setPackage(packageName);
        var ris = queryIntentActivities(intentToResolve, intentToResolve.getType(), 0, 0);

        // Otherwise, try to find a main launcher activity.
        if (ris == null || ris.getList().size() == 0) {
            // reuse the intent instance
            intentToResolve.removeCategory(Intent.CATEGORY_INFO);
            intentToResolve.addCategory(Intent.CATEGORY_LAUNCHER);
            intentToResolve.setPackage(packageName);
            ris = queryIntentActivities(intentToResolve, intentToResolve.getType(), 0, 0);
        }
        if (ris == null || ris.getList().size() == 0) {
            return null;
        }
        Intent intent = new Intent(intentToResolve);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.setClassName(ris.getList().get(0).activityInfo.packageName,
                ris.getList().get(0).activityInfo.name);
        return intent;
    }

    public static void clearApplicationProfileData(String packageName) throws RemoteException {
        IPackageManager pm = getPackageManager();
        if (pm == null) return;
        pm.clearApplicationProfileData(packageName);
    }

    public static boolean performDexOptMode(String packageName) throws RemoteException {
        if ("system".equals(packageName)) {
            if (Build.VERSION.SDK_INT < 31) {
                return false;
            }
            try {
                return Runtime.getRuntime().exec(new String[]{"/apex/com.android.art/bin/odrefresh", "--force-compile"}).waitFor() == 80;
            } catch (Exception e) {
                Log.e(TAG, "execute odrefresh failed", e);
                return false;
            }
        }
        var service = ServiceManager.getService("package");
        if (service == null) {
            Log.e(TAG, "Cannot get pm");
            return false;
        }
        var latch = new CountDownLatch(1);
        var result = new int[]{-1};
        var receiver = new ResultReceiver(null) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                result[0] = resultCode;
                latch.countDown();
            }
        };
        FileDescriptor fd = null;
        try {
            fd = Os.open("/dev/null", OsConstants.O_RDWR | OsConstants.O_CLOEXEC, 0);
            HiddenApiBridge.IBinder_shellCommand(service, fd, fd, fd,
                    new String[]{"compile", "-r", "inactive", "-f", packageName}, receiver);
            if (!latch.await(120L, TimeUnit.SECONDS)) {
                Log.e(TAG, "DexOpt shellCommand timed out");
            }
            return result[0] == 0;
        } catch (ErrnoException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            Log.e(TAG, "DexOpt shellCommand failed", e);
            return false;
        } finally {
            if (fd != null) {
                try {
                    Os.close(fd);
                } catch (ErrnoException ignored) {
                }
            }
        }
    }
}
