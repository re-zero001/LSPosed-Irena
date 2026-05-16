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
 * Copyright (C) 2020 EdXposed Contributors
 * Copyright (C) 2021 LSPosed Contributors
 */

package org.lsposed.manager.util;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.util.Pair;

import org.lsposed.lspd.models.UserInfo;
import org.lsposed.lspd.models.ModuleInfo;
import org.lsposed.manager.App;
import org.lsposed.manager.ConfigManager;
import org.lsposed.manager.repo.RepoLoader;
import org.lsposed.manager.repo.model.OnlineModule;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class ModuleUtil {
    // xposedminversion below this
    public static int MIN_MODULE_VERSION = 2; // reject modules with
    private static ModuleUtil instance = null;
    private final Object reloadLock = new Object();
    private final PackageManager pm;
    private final Set<ModuleListener> listeners = ConcurrentHashMap.newKeySet();
    private volatile Set<Pair<String, Integer>> enabledModules = new HashSet<>();
    private volatile List<UserInfo> users = new ArrayList<>();
    private volatile Map<Pair<String, Integer>, InstalledModule> installedModules = new HashMap<>();
    private volatile boolean modulesLoaded = false;
    private volatile int enabledModulesCount = 0;
    private boolean reloadRunning = false;
    private boolean reloadRequested = false;

    private ModuleUtil() {
        pm = App.getInstance().getPackageManager();
    }

    public boolean isModulesLoaded() {
        return modulesLoaded;
    }

    public static synchronized ModuleUtil getInstance() {
        if (instance == null) {
            instance = new ModuleUtil();
            instance.scheduleReloadInstalledModules();
        }
        return instance;
    }

    public void scheduleReloadInstalledModules() {
        synchronized (this) {
            reloadRequested = true;
            if (reloadRunning) {
                return;
            }
            reloadRunning = true;
        }
        App.getExecutorService().submit(() -> {
            while (true) {
                synchronized (this) {
                    if (!reloadRequested) {
                        reloadRunning = false;
                        return;
                    }
                    reloadRequested = false;
                }
                reloadInstalledModules();
            }
        });
    }

    public void reloadInstalledModules() {
        synchronized (reloadLock) {
            reloadInstalledModulesLocked();
        }
    }

    private void reloadInstalledModulesLocked() {
        synchronized (this) {
            modulesLoaded = false;
        }
        if (!ConfigManager.isBinderAlive()) {
            synchronized (this) {
                modulesLoaded = true;
            }
            return;
        }

        Map<Pair<String, Integer>, InstalledModule> modules = new HashMap<>();
        var loadedUsers = ConfigManager.getUsers();
        var enabled = new HashSet<Pair<String, Integer>>();
        for (var moduleInfo : ConfigManager.getInstalledModules(-1)) {
            if (moduleInfo.installedUsers != null) {
                for (var userId : moduleInfo.installedUsers) {
                    modules.put(Pair.create(moduleInfo.packageName, userId), new InstalledModule(moduleInfo, userId));
                }
            }
            if (moduleInfo.enabledUsers != null) {
                for (var userId : moduleInfo.enabledUsers) {
                    enabled.add(Pair.create(moduleInfo.packageName, userId));
                }
            }
        }

        synchronized (this) {
            installedModules = modules;
            users = loadedUsers;
            enabledModules = enabled;
            enabledModulesCount = enabled.size();
            modulesLoaded = true;
        }
        listeners.forEach(ModuleListener::onModulesReloaded);
    }

    @Nullable
    public List<UserInfo> getUsers() {
        return modulesLoaded ? users : null;
    }

    synchronized public InstalledModule reloadSingleModule(String packageName, int userId) {
        return reloadSingleModule(packageName, userId, false);
    }

    synchronized public InstalledModule reloadSingleModule(String packageName, int userId, boolean packageFullyRemoved) {
        var moduleInfo = packageFullyRemoved ? null : ConfigManager.getModuleInfo(packageName, userId);
        var module = updateModuleCache(packageName, userId, packageFullyRemoved, moduleInfo);
        listeners.forEach(ModuleListener::onModulesReloaded);
        return module;
    }

    @Nullable
    public InstalledModule getModule(String packageName, int userId) {
        return modulesLoaded ? installedModules.get(Pair.create(packageName, userId)) : null;
    }

    @Nullable
    public InstalledModule getModule(String packageName) {
        return getModule(packageName, 0);
    }

    @Nullable
    public Map<Pair<String, Integer>, InstalledModule> getModules() {
        return modulesLoaded ? installedModules : null;
    }

    public boolean setModuleEnabled(String packageName, int userId, boolean enabled) {
        if (!ConfigManager.setModuleEnabled(packageName, userId, enabled)) {
            return false;
        }
        synchronized (this) {
            var modules = new HashSet<>(enabledModules);
            if (enabled) {
                modules.add(Pair.create(packageName, userId));
            } else {
                modules.remove(Pair.create(packageName, userId));
            }
            enabledModules = modules;
            enabledModulesCount = modules.size();
        }
        return true;
    }

    public boolean isModuleEnabled(String packageName, int userId) {
        return enabledModules.contains(Pair.create(packageName, userId));
    }

    public int getEnabledModulesCount() {
        return modulesLoaded ? enabledModules.size() : -1;
    }

    public int getCachedEnabledModulesCount() {
        return enabledModulesCount;
    }

    synchronized public void onModuleChanged(String packageName, int userId, boolean removed, @Nullable ModuleInfo moduleInfo) {
        updateModuleCache(packageName, userId, removed, moduleInfo);
        listeners.forEach(ModuleListener::onModulesReloaded);
    }

    @Nullable
    private InstalledModule updateModuleCache(String packageName, int userId, boolean removed, @Nullable ModuleInfo moduleInfo) {
        if (packageName == null) return null;
        var modules = new HashMap<>(installedModules);
        var enabled = new HashSet<>(enabledModules);
        modules.keySet().removeIf(key -> packageName.equals(key.first)
                && (removed || key.second == userId || moduleInfo != null && !contains(moduleInfo.installedUsers, key.second)));
        enabled.removeIf(key -> packageName.equals(key.first)
                && (removed || moduleInfo != null || key.second == userId));
        if (removed || moduleInfo == null) {
            installedModules = modules;
            enabledModules = enabled;
            enabledModulesCount = enabled.size();
            return null;
        }
        if (moduleInfo.enabledUsers != null) {
            for (var enabledUser : moduleInfo.enabledUsers) {
                enabled.add(Pair.create(packageName, enabledUser));
            }
        }
        InstalledModule result = null;
        if (moduleInfo.installedUsers != null) {
            for (var installedUser : moduleInfo.installedUsers) {
                var module = new InstalledModule(moduleInfo, installedUser);
                modules.put(Pair.create(packageName, installedUser), module);
                if (installedUser == userId) {
                    result = module;
                }
            }
        } else if (userId >= 0) {
            result = new InstalledModule(moduleInfo, userId);
            modules.put(Pair.create(packageName, userId), result);
        }
        installedModules = modules;
        enabledModules = enabled;
        enabledModulesCount = enabled.size();
        if (result != null) {
            var changed = result;
            listeners.forEach(listener -> listener.onSingleModuleReloaded(changed));
        }
        return result;
    }

    private static boolean contains(@Nullable int[] array, int value) {
        if (array == null) return false;
        for (var item : array) {
            if (item == value) return true;
        }
        return false;
    }

    public void addListener(ModuleListener listener) {
        listeners.add(listener);
    }

    public void removeListener(ModuleListener listener) {
        listeners.remove(listener);
    }

    public interface ModuleListener {
        /**
         * Called whenever one (previously or now) installed module has been
         * reloaded
         */
        default void onSingleModuleReloaded(InstalledModule module) {

        }

        default void onModulesReloaded() {

        }
    }

    public class InstalledModule {
        //private static final int FLAG_FORWARD_LOCK = 1 << 29;
        public final int userId;
        public final String packageName;
        public final String versionName;
        public final long versionCode;
        public final boolean legacy;
        public final int minVersion;
        public final int targetVersion;
        public final boolean staticScope;
        public final long installTime;
        public final long updateTime;
        public final ApplicationInfo app;
        public final PackageInfo pkg;
        private String appName; // loaded lazily
        private String description; // loaded lazily
        private List<String> scopeList; // loaded lazily

        private InstalledModule(ModuleInfo moduleInfo, int userId) {
            pkg = moduleInfo.packageInfo;
            app = new ApplicationInfo(pkg.applicationInfo);
            app.uid = userId * App.PER_USER_RANGE + moduleInfo.uid % App.PER_USER_RANGE;
            this.userId = userId;
            packageName = moduleInfo.packageName;
            versionName = pkg.versionName;
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                versionCode = pkg.versionCode;
            } else {
                versionCode = pkg.getLongVersionCode();
            }
            installTime = pkg.firstInstallTime;
            updateTime = pkg.lastUpdateTime;
            legacy = moduleInfo.legacy;
            minVersion = moduleInfo.minVersion;
            targetVersion = moduleInfo.targetVersion;
            staticScope = moduleInfo.staticScope;
            scopeList = moduleInfo.scopeList == null ? null : new ArrayList<>(Arrays.asList(moduleInfo.scopeList));
        }

        public boolean isInstalledOnExternalStorage() {
            return (app.flags & ApplicationInfo.FLAG_EXTERNAL_STORAGE) != 0;
        }

        public synchronized String getAppName() {
            if (appName == null)
                appName = app.loadLabel(pm).toString();
            return appName;
        }

        public String getDescription() {
            if (this.description != null) return this.description;
            String descriptionTmp = "";
            if (legacy) {
                Object descriptionRaw = app.metaData.get("xposeddescription");
                if (descriptionRaw instanceof String) {
                    descriptionTmp = ((String) descriptionRaw).trim();
                } else if (descriptionRaw instanceof Integer) {
                    try {
                        int resId = (Integer) descriptionRaw;
                        if (resId != 0)
                            descriptionTmp = pm.getResourcesForApplication(app).getString(resId).trim();
                    } catch (Exception ignored) {
                    }
                }
            } else {
                var des = app.loadDescription(pm);
                if (des != null) descriptionTmp = des.toString();
            }
            this.description = descriptionTmp;
            return this.description;
        }

        public List<String> getScopeList() {
            if (scopeList != null) return scopeList;
            List<String> list = null;
            try {
                int scopeListResourceId = app.metaData.getInt("xposedscope");
                if (scopeListResourceId != 0) {
                    list = Arrays.asList(pm.getResourcesForApplication(app).getStringArray(scopeListResourceId));
                } else {
                    String scopeListString = app.metaData.getString("xposedscope");
                    if (scopeListString != null)
                        list = Arrays.asList(scopeListString.split(";"));
                }
            } catch (Exception ignored) {
            }
            if (list == null) {
                OnlineModule module = RepoLoader.getInstance().getOnlineModule(packageName);
                if (module != null && module.getScope() != null) {
                    list = module.getScope();
                }
            }
            if (list != null) {
                //For historical reasons, legacy modules use the opposite name.
                //https://github.com/rovo89/XposedBridge/commit/6b49688c929a7768f3113b4c65b429c7a7032afa
                list.replaceAll(s ->
                    switch (s) {
                        case "android" -> "system";
                        case "system" -> "android";
                        default -> s;
                    }
                );
                scopeList = list;
            }
            return scopeList;
        }

        public PackageInfo getPackageInfo() {
            return pkg;
        }

        @NonNull
        @Override
        public String toString() {
            return getAppName();
        }
    }
}
