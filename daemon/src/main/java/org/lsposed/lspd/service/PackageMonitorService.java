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

import static org.lsposed.lspd.service.PackageService.MATCH_ALL_FLAGS;
import static org.lsposed.lspd.service.ServiceManager.TAG;
import static org.lsposed.lspd.service.ServiceManager.existsInGlobalNamespace;
import static org.lsposed.lspd.service.ServiceManager.toGlobalNamespace;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.RemoteException;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

final class PackageMonitorService {
    private static final int MSG_UPDATE_ALL = 0;
    private static final int MSG_UPDATE_PACKAGE = 1;
    private static final int MSG_REMOVE_PACKAGE = 2;

    private static PackageMonitorService instance;

    private final ConcurrentHashMap<String, ModuleInfo> modules = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> packageApks = new ConcurrentHashMap<>();
    private final Handler handler;
    private boolean initialized = false;

    static synchronized PackageMonitorService getInstance() {
        if (instance == null) {
            instance = new PackageMonitorService();
        }
        return instance;
    }

    private PackageMonitorService() {
        var handlerThread = new HandlerThread("LSPPackageMonitorService");
        handlerThread.start();
        handler = new Handler(handlerThread.getLooper(), message -> {
            switch (message.what) {
                case MSG_UPDATE_ALL -> updateAllPackages();
                case MSG_UPDATE_PACKAGE -> {
                    var request = (PackageRequest) message.obj;
                    updatePackage(request.packageName, request.userId);
                }
                case MSG_REMOVE_PACKAGE -> {
                    var request = (PackageRequest) message.obj;
                    removePackage(request.packageName, request.userId, request.allUsers);
                }
                default -> {
                    return false;
                }
            }
            return true;
        });
    }

    void updateAllPackagesAsync() {
        handler.obtainMessage(MSG_UPDATE_ALL).sendToTarget();
    }

    void updatePackageAsync(String packageName, int userId) {
        if (packageName == null) return;
        handler.obtainMessage(MSG_UPDATE_PACKAGE, new PackageRequest(packageName, userId, false)).sendToTarget();
    }

    void removePackageAsync(String packageName, int userId, boolean allUsers) {
        if (packageName == null) return;
        handler.obtainMessage(MSG_REMOVE_PACKAGE, new PackageRequest(packageName, userId, allUsers)).sendToTarget();
    }

    @Nullable
    ModuleInfo getModuleInfo(String packageName, int userId) throws RemoteException {
        if (packageName == null || packageName.equals("lspd")) return null;
        synchronized (this) {
            var moduleInfo = modules.get(packageName);
            if (isValidModuleInfo(moduleInfo, userId)) {
                return moduleInfo;
            }
            moduleInfo = updatePackageLocked(packageName, userId).moduleInfo;
            return isValidModuleInfo(moduleInfo, userId) ? moduleInfo : null;
        }
    }

    List<org.lsposed.lspd.models.ModuleInfo> getInstalledModules(int userId) throws RemoteException {
        synchronized (this) {
            if (!initialized) {
                updateAllPackagesLocked();
            }
            return modules.values().stream()
                    .filter(moduleInfo -> isValidModuleInfo(moduleInfo, userId))
                    .map(ModuleInfo::toParcelable)
                    .collect(Collectors.toList());
        }
    }

    PackageState updatePackage(String packageName, int userId) {
        if (packageName == null || packageName.equals("lspd")) return PackageState.empty(packageName);
        synchronized (this) {
            try {
                return updatePackageLocked(packageName, userId);
            } catch (RemoteException e) {
                Log.w(TAG, "Get package info of " + packageName, e);
                return PackageState.empty(packageName);
            }
        }
    }

    PackageState removePackage(String packageName, int userId, boolean allUsers) {
        if (packageName == null || packageName.equals("lspd")) return PackageState.empty(packageName);
        synchronized (this) {
            var oldModule = modules.get(packageName);
            if (allUsers) {
                modules.remove(packageName);
                packageApks.remove(packageName);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Dex2OatService.prunePackage(packageName);
                }
                return new PackageState(packageName, oldModule, oldModule != null);
            }
            if (oldModule != null && oldModule.apkPath != null && existsInGlobalNamespace(oldModule.apkPath)
                    && PackageService.getPackageState(packageName, userId) == PackageService.PackageState.HIDDEN) {
                Log.d(TAG, "removePackage: package is hidden rather than uninstalled: " + packageName + " userId=" + userId);
                return new PackageState(packageName, oldModule, true);
            }
            try {
                var state = updatePackageLocked(packageName, -1);
                return state.xposedModule ? state : new PackageState(packageName, oldModule, oldModule != null);
            } catch (RemoteException e) {
                Log.w(TAG, "Get package info of " + packageName, e);
                return new PackageState(packageName, oldModule, oldModule != null);
            }
        }
    }

    private void updateAllPackages() {
        synchronized (this) {
            try {
                updateAllPackagesLocked();
            } catch (RemoteException e) {
                Log.w(TAG, "update package monitor cache", e);
            }
        }
    }

    private void updateAllPackagesLocked() throws RemoteException {
        if (!PackageService.isAlive()) return;
        var packageNames = ConcurrentHashMap.<String>newKeySet();
        for (var packageInfo : PackageService.getInstalledPackages(MATCH_ALL_FLAGS | PackageManager.GET_META_DATA, 0)) {
            if (packageInfo == null || packageInfo.applicationInfo == null) continue;
            packageNames.add(packageInfo.packageName);
            updatePackageLocked(packageInfo, packageInfo.applicationInfo.uid / PackageService.PER_USER_RANGE);
        }
        modules.keySet().retainAll(packageNames);
        packageApks.keySet().retainAll(packageNames);
        initialized = true;
    }

    private PackageState updatePackageLocked(String packageName, int userId) throws RemoteException {
        var packageInfo = findPackageInfo(packageName, userId);
        if (packageInfo == null || packageInfo.applicationInfo == null) {
            modules.remove(packageName);
            packageApks.remove(packageName);
            return PackageState.empty(packageName);
        }
        return updatePackageLocked(packageInfo, userId);
    }

    private PackageState updatePackageLocked(@Nullable PackageInfo packageInfo, int userId) throws RemoteException {
        if (packageInfo == null || packageInfo.applicationInfo == null) {
            return PackageState.empty(null);
        }
        var packageName = packageInfo.packageName;
        packageApks.put(packageName, new HashSet<>(collectApks(packageInfo.applicationInfo)));
        var moduleInfo = modules.get(packageName);
        if (isSameApkParent(packageInfo.applicationInfo.sourceDir, moduleInfo)) {
            Log.d(TAG, "updatePackageLocked: skip caching " + packageName);
            moduleInfo = moduleInfo.withPackageInfo(packageInfo, collectInstalledUsers(packageName));
        } else {
            moduleInfo = parseModule(packageInfo);
        }
        var xposedModule = isXposedModule(packageInfo, moduleInfo);
        if (moduleInfo != null) {
            modules.put(packageName, moduleInfo);
        } else {
            modules.remove(packageName);
        }
        return new PackageState(packageName, moduleInfo, xposedModule);
    }

    private boolean isSameApkParent(String apkPath, @Nullable ModuleInfo moduleInfo) {
        if (apkPath == null || moduleInfo == null || moduleInfo.apkPath == null || !existsInGlobalNamespace(moduleInfo.apkPath)) {
            return false;
        }
        return Objects.equals(new File(apkPath).getParent(), new File(moduleInfo.apkPath).getParent());
    }

    @Nullable
    private PackageInfo findPackageInfo(String packageName, int userId) throws RemoteException {
        if (userId >= 0) {
            var packageInfo = findPackageInfoForUser(packageName, userId);
            if (packageInfo != null) {
                return packageInfo;
            }
        }
        if (!UserService.isAlive()) return null;
        for (var user : UserService.getUsers()) {
            var packageInfo = findPackageInfoForUser(packageName, user.id);
            if (packageInfo != null) {
                return packageInfo;
            }
        }
        return null;
    }

    @Nullable
    private PackageInfo findPackageInfoForUser(String packageName, int userId) throws RemoteException {
        if (!PackageService.isPackageAvailable(packageName, userId, true)) return null;
        var packageInfo = PackageService.getPackageInfo(packageName, MATCH_ALL_FLAGS | PackageManager.GET_META_DATA, userId);
        if (packageInfo == null || packageInfo.applicationInfo == null) return null;
        return packageInfo;
    }

    @Nullable
    private ModuleInfo parseModule(PackageInfo packageInfo) throws RemoteException {
        var applicationInfo = packageInfo.applicationInfo;
        if (applicationInfo == null) return null;
        var apks = collectApks(applicationInfo);
        packageApks.put(packageInfo.packageName, new HashSet<>(apks));

        for (var apk : apks) {
            if (apk == null) {
                Log.w(TAG, packageInfo.packageName + " has null apk path???");
                continue;
            }
            var moduleInfo = parseModuleApk(apk, packageInfo, applicationInfo);
            if (moduleInfo != null) {
                return moduleInfo;
            }
        }
        return null;
    }

    @Nullable
    private ModuleInfo parseModuleApk(String apk, PackageInfo packageInfo, ApplicationInfo applicationInfo) throws RemoteException {
        try (var zip = new ZipFile(toGlobalNamespace(apk))) {
            var legacyMinVersion = readLegacyMinVersion(zip, applicationInfo);
            var minVersion = legacyMinVersion;
            var targetVersion = legacyMinVersion;
            var legacy = true;
            var staticScope = false;
            Set<String> scopeList = null;
            var modernProperties = readModernModuleProperties(zip);
            if (modernProperties != null) {
                var modernMinVersion = readIntPart(modernProperties.getProperty("minApiVersion"), 0);
                var modernTargetVersion = readIntPart(modernProperties.getProperty("targetApiVersion"), 0);
                if (modernTargetVersion >= 100) {
                    if (modernMinVersion < 100) {
                        modernMinVersion = 100;
                    }
                    if (modernTargetVersion < modernMinVersion) {
                        modernTargetVersion = modernMinVersion;
                    }
                    minVersion = modernMinVersion;
                    targetVersion = modernTargetVersion;
                    legacy = false;
                    staticScope = TextUtils.equals(modernProperties.getProperty("staticScope", ""), "true");
                    scopeList = readStaticScope(zip);
                }
            }
            if (targetVersion == 0) {
                return null;
            }
            var installedUsers = collectInstalledUsers(packageInfo.packageName);
            installedUsers.add(applicationInfo.uid / PackageService.PER_USER_RANGE);
            return new ModuleInfo(packageInfo.packageName, apk, applicationInfo.uid,
                    minVersion, targetVersion, legacy, staticScope, packageInfo, scopeList,
                    installedUsers);
        } catch (IOException ignored) {
        }
        return null;
    }

    @Nullable
    private Properties readModernModuleProperties(ZipFile zip) throws IOException {
        if (zip.getEntry("META-INF/xposed/java_init.list") == null) return null;
        var propEntry = zip.getEntry("META-INF/xposed/module.prop");
        if (propEntry == null) return null;
        var properties = new Properties();
        try (var inputStream = zip.getInputStream(propEntry)) {
            properties.load(inputStream);
        }
        return properties;
    }

    private int readLegacyMinVersion(ZipFile zip, ApplicationInfo applicationInfo) {
        if (zip.getEntry("assets/xposed_init") == null || applicationInfo.metaData == null) return 0;
        var minVersionRaw = applicationInfo.metaData.get("xposedminversion");
        if (minVersionRaw instanceof Integer) {
            return (Integer) minVersionRaw;
        } else if (minVersionRaw instanceof String) {
            return readIntPart((String) minVersionRaw, 0);
        }
        return 0;
    }

    private int readIntPart(String value, int fallback) {
        if (value == null) return fallback;
        value = value.trim();
        if (value.isEmpty()) return fallback;
        var result = 0;
        var length = value.length();
        var offset = 0;
        for (; offset < length; offset++) {
            var c = value.charAt(offset);
            if ('0' <= c && c <= '9') {
                result = result * 10 + (c - '0');
            } else {
                break;
            }
        }
        return offset == 0 ? fallback : result;
    }

    @Nullable
    private Set<String> readStaticScope(ZipFile zip) throws IOException {
        var scopeEntry = zip.getEntry("META-INF/xposed/scope.list");
        if (scopeEntry == null) return Collections.emptySet();
        try (var reader = new BufferedReader(new InputStreamReader(zip.getInputStream(scopeEntry), StandardCharsets.UTF_8))) {
            return reader.lines().collect(Collectors.toSet());
        }
    }

    private boolean isXposedModule(PackageInfo packageInfo, @Nullable ModuleInfo moduleInfo) {
        if (moduleInfo != null) return true;
        var applicationInfo = packageInfo.applicationInfo;
        if (applicationInfo == null) return false;
        if (applicationInfo.metaData != null && applicationInfo.metaData.containsKey("xposedminversion")) {
            return true;
        }
        for (var apk : collectApks(applicationInfo)) {
            if (apk == null) continue;
            try (var zip = new ZipFile(toGlobalNamespace(apk))) {
                if (zip.getEntry("META-INF/xposed/java_init.list") != null) {
                    return true;
                }
            } catch (IOException ignored) {
            }
        }
        return false;
    }

    private List<String> collectApks(ApplicationInfo applicationInfo) {
        var apks = new ArrayList<String>();
        if (applicationInfo.sourceDir != null) {
            apks.add(applicationInfo.sourceDir);
        }
        if (applicationInfo.splitSourceDirs != null) {
            Collections.addAll(apks, applicationInfo.splitSourceDirs);
        }
        return apks;
    }

    private Set<Integer> collectInstalledUsers(String packageName) throws RemoteException {
        var users = new HashSet<Integer>();
        if (!UserService.isAlive()) return users;
        for (var user : UserService.getUsers()) {
            if (PackageService.isPackageAvailable(packageName, user.id, true)) {
                users.add(user.id);
            }
        }
        return users;
    }

    private boolean isValidModuleInfo(@Nullable ModuleInfo moduleInfo, int userId) {
        if (moduleInfo == null) return false;
        if (moduleInfo.apkPath == null || !existsInGlobalNamespace(moduleInfo.apkPath)) return false;
        if (userId == -1) return true;
        return moduleInfo.installedUsers.contains(userId);
    }

    static final class ModuleInfo {
        final String packageName;
        final String apkPath;
        final int uid;
        final int minVersion;
        final int targetVersion;
        final boolean legacy;
        final boolean staticScope;
        final PackageInfo packageInfo;
        final Set<String> scopeList;
        final Set<Integer> installedUsers;

        ModuleInfo(String packageName, String apkPath, int uid, int minVersion, int targetVersion, boolean legacy, boolean staticScope,
                   PackageInfo packageInfo, @Nullable Set<String> scopeList, Set<Integer> installedUsers) {
            this.packageName = packageName;
            this.apkPath = apkPath;
            this.uid = uid;
            this.minVersion = minVersion;
            this.targetVersion = targetVersion;
            this.legacy = legacy;
            this.staticScope = staticScope;
            this.packageInfo = packageInfo;
            this.scopeList = scopeList;
            this.installedUsers = installedUsers;
        }

        org.lsposed.lspd.models.ModuleInfo toParcelable() {
            var result = new org.lsposed.lspd.models.ModuleInfo();
            result.packageName = packageName;
            result.apkPath = apkPath;
            result.uid = uid;
            result.minVersion = minVersion;
            result.targetVersion = targetVersion;
            result.legacy = legacy;
            result.staticScope = staticScope;
            result.packageInfo = packageInfo;
            result.scopeList = scopeList == null ? null : scopeList.toArray(String[]::new);
            result.installedUsers = installedUsers.stream().mapToInt(Integer::intValue).toArray();
            result.enabledUsers = ConfigManager.getInstance().getEnabledUsers(packageName).stream().mapToInt(Integer::intValue).toArray();
            return result;
        }

        ModuleInfo withPackageInfo(PackageInfo packageInfo, Set<Integer> installedUsers) {
            var applicationInfo = packageInfo.applicationInfo;
            return new ModuleInfo(packageName, apkPath, applicationInfo == null ? uid : applicationInfo.uid,
                    minVersion, targetVersion, legacy, staticScope, packageInfo, scopeList, installedUsers);
        }
    }

    static final class PackageState {
        final String packageName;
        final ModuleInfo moduleInfo;
        final boolean xposedModule;

        PackageState(String packageName, @Nullable ModuleInfo moduleInfo, boolean xposedModule) {
            this.packageName = packageName;
            this.moduleInfo = moduleInfo;
            this.xposedModule = xposedModule;
        }

        static PackageState empty(String packageName) {
            return new PackageState(packageName, null, false);
        }
    }

    private static final class PackageRequest {
        final String packageName;
        final int userId;
        final boolean allUsers;

        PackageRequest(String packageName, int userId, boolean allUsers) {
            this.packageName = Objects.requireNonNull(packageName);
            this.userId = userId;
            this.allUsers = allUsers;
        }
    }
}
