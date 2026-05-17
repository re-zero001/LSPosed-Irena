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
 * Copyright (C) 2022 LSPosed Contributors
 */

package org.lsposed.lspd.service;

import static org.lsposed.lspd.ILSPManagerService.DEX2OAT_CRASHED;
import static org.lsposed.lspd.ILSPManagerService.DEX2OAT_MOUNT_FAILED;
import static org.lsposed.lspd.ILSPManagerService.DEX2OAT_OK;

import android.content.ContentValues;
import android.content.pm.ApplicationInfo;
import android.content.pm.IPackageManager;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.database.SQLException;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import android.os.Build;
import android.os.RemoteException;
import android.os.SELinux;
import android.util.Log;

import androidx.annotation.RequiresApi;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@RequiresApi(Build.VERSION_CODES.Q)
public class Dex2OatService {
    private static final String TAG = "LSPosedDex2Oat";
    private static final String WRAPPER = "/data/adb/modules/zygisk_lsposed/bin/dex2oat";
    private static final String PRELOAD32 = "/data/adb/modules/zygisk_lsposed/lib/libpreload32.so";
    private static final String PRELOAD64 = "/data/adb/modules/zygisk_lsposed/lib/libpreload64.so";
    private static final String DEX2OAT_EXEC_CON = "u:object_r:dex2oat_exec:s0";
    private static final String SYSTEM_FILE_CON = "u:object_r:system_file:s0";
    private static final File DEX2OAT_DB = new File("/data/adb/lspd/config/dex2oat_service.db");
    private static final String[] ABIS = {"arm64", "arm", "x86_64", "x86"};
    private static final String[] CLEAN_SUFFIXES = {
            ".oat", ".odex", ".vdex", ".art", "@classes.dex", ".sdm", ".sdc"
    };

    private static Dex2OatService service;
    private static int compatibility = DEX2OAT_CRASHED;

    private final Object dbLock = new Object();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private SQLiteDatabase db;

    private Dex2OatService(boolean openDb) throws SQLException {
        if (!openDb) {
            db = null;
            return;
        }

        SQLiteDatabase.OpenParams.Builder params = new SQLiteDatabase.OpenParams.Builder()
                .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY | SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
                .setErrorHandler(database -> Log.w(TAG, "dex2oat database corrupted"));
        params.setSynchronousMode("NORMAL");

        db = SQLiteDatabase.openDatabase(DEX2OAT_DB.getAbsoluteFile(), params.build());
        synchronized (dbLock) {
            SQLiteStatement managed = db.compileStatement(
                    "CREATE TABLE IF NOT EXISTS managed_odex (pkg text NOT NULL,apk_path text NOT NULL,odex_path text NOT NULL, odex_mtime integer,PRIMARY KEY (pkg, apk_path));");
            SQLiteStatement deps = db.compileStatement(
                    "CREATE TABLE IF NOT EXISTS pkg_dependency (referer text NOT NULL,referee text NOT NULL,PRIMARY KEY(referer, referee));");
            managed.execute();
            deps.execute();
            db.setVersion(1);
        }
    }

    public Dex2OatService() {
    }

    public void start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            setDex2OatFlags();
            return;
        }

        SELinux.setFileContext(WRAPPER, DEX2OAT_EXEC_CON);
        SELinux.setFileContext(PRELOAD32, SYSTEM_FILE_CON);
        SELinux.setFileContext(PRELOAD64, SYSTEM_FILE_CON);

        int rc = nativeStart();
        if (rc == 0) {
            try {
                service = new Dex2OatService(true);
                compatibility = DEX2OAT_OK;
            } catch (Throwable t) {
                Log.e(TAG, "open dex2oat db", t);
                service = null;
                unmountWrapper();
                compatibility = DEX2OAT_CRASHED;
                setDex2OatFlags();
            }
            return;
        }

        compatibility = rc == 1 ? DEX2OAT_MOUNT_FAILED : DEX2OAT_CRASHED;
        setDex2OatFlags();
    }

    public int getCompatibility() {
        return compatibility;
    }

    public static void setCompatibilityEnabled(boolean enabled) {
        if (compatibility != DEX2OAT_OK) return;
        if (!enabled) {
            unmountWrapper();
        } else if (!mountWrapper()) {
            compatibility = DEX2OAT_MOUNT_FAILED;
        }
    }

    public static void dumpDex2OatTables(ZipOutputStream out) throws IOException {
        Dex2OatService current = service;
        if (current == null || current.db == null) return;

        synchronized (current.dbLock) {
            out.putNextEntry(new ZipEntry("dex2oat_managed.txt"));
            try (Cursor cursor = current.db.query("managed_odex", null, null, null,
                    null, null, null)) {
                dumpCursor(cursor, out);
            }

            out.putNextEntry(new ZipEntry("dex2oat_dep.txt"));
            try (Cursor cursor = current.db.query("pkg_dependency", null, null, null,
                    null, null, null)) {
                dumpCursor(cursor, out);
            }
            out.closeEntry();
        }
    }

    private static void dumpCursor(Cursor cursor, ZipOutputStream out) throws IOException {
        String[] columns = cursor.getColumnNames();
        out.write(String.join("\t", columns).getBytes(StandardCharsets.UTF_8));
        out.write('\n');
        while (cursor.moveToNext()) {
            for (int i = 0; i < columns.length; i++) {
                if (i != 0) out.write('\t');
                String value = cursor.isNull(i) ? "" : cursor.getString(i);
                out.write(value.getBytes(StandardCharsets.UTF_8));
            }
            out.write('\n');
        }
    }

    public static boolean onApplicationDexLoaded(String apkPath, String processName, int uid) {
        Dex2OatService current = service;
        if (current != null && current.db != null) {
            current.checkManagedOdexThenRecordDependency(apkPath, processName, uid);
        }
        return true;
    }

    public static void prunePackage(String packageName) {
        Dex2OatService current = service;
        if (current == null || current.db == null || packageName == null) return;
        Log.d(TAG, "prune " + packageName);
        synchronized (current.dbLock) {
            current.db.delete("managed_odex", "pkg = ?", new String[]{packageName});
            current.db.delete("pkg_dependency", "referer = ? or referee = ?",
                    new String[]{packageName, packageName});
        }
        Log.d(TAG, "pruned records for " + packageName);
    }

    public static String apkPathToPackage(String apkPath) {
        int dash;
        if (apkPath != null && apkPath.startsWith("/data/app/")) {
            String[] parts = apkPath.substring(1).split("/");
            for (int i = 2; i < parts.length; i++) {
                String part = parts[i];
                if (!part.startsWith("~~") && (dash = part.indexOf('-')) >= 0) {
                    return part.substring(0, dash);
                }
            }
        }

        try {
            for (PackageInfo packageInfo : PackageService.getInstalledPackagesFromAllUsers(0, false).getList()) {
                ApplicationInfo info = packageInfo.applicationInfo;
                if (info == null) continue;
                if (apkPath != null && apkPath.equals(info.sourceDir)) return info.packageName;
                if (info.splitSourceDirs == null) continue;
                for (String split : info.splitSourceDirs) {
                    if (apkPath != null && apkPath.equals(split)) return info.packageName;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "apkPathToPackage: query " + apkPath, t);
        }
        return null;
    }

    private static boolean isNoInlineNeeded(String apkPath) {
        Log.d(TAG, "checking noinline for " + apkPath);
        if (apkPath == null || !new File("/proc/1/root".concat(apkPath)).exists()) {
            Log.d(TAG, "apk file not exists");
            Log.w(TAG, "dex2oat: no rules matched " + apkPath);
            return true;
        }

        String pkg = apkPathToPackage(apkPath);
        if (pkg == null) {
            Log.d(TAG, "no pkg found");
            return true;
        }

        ConfigManager config = ConfigManager.getInstance();
        if (config.isPackageInModuleScope(pkg)) {
            Log.d(TAG, "pkg " + pkg + " is hooked");
            return true;
        }

        Dex2OatService current = service;
        if (current == null || current.db == null) return false;

        LinkedList<String> referers = new LinkedList<>();
        synchronized (current.dbLock) {
            try (Cursor cursor = current.db.query("pkg_dependency", new String[]{"referer"}, "referee = ?",
                    new String[]{pkg}, null, null, null)) {
                int column = cursor.getColumnIndex("referer");
                while (cursor.moveToNext()) {
                    referers.add(cursor.getString(column));
                }
            }
        }

        for (String referer : referers) {
            if (config.isPackageInModuleScope(referer)) {
                Log.d(TAG, "pkg " + pkg + " is referenced by hooked " + referer);
                return true;
            }
        }
        return false;
    }

    private static void recordDex2oat(String apkPath, String odexPath, String realOdexPath) {
        Log.d(TAG, "record dex2oat apkPath=" + apkPath + " odexPath=" + odexPath + " real=" + realOdexPath);
        Dex2OatService current = service;
        if (current == null || current.db == null) return;
        if (apkPath == null || odexPath == null || realOdexPath == null ||
                apkPath.isEmpty() || odexPath.isEmpty() || realOdexPath.isEmpty()) {
            return;
        }

        String pkg = apkPathToPackage(apkPath);
        if (pkg == null) return;

        File real = new File(realOdexPath);
        if (!real.exists()) {
            Log.d(TAG, "odex not exist??");
        }
        long mtime = real.lastModified();

        ContentValues values = new ContentValues();
        values.put("pkg", pkg);
        values.put("apk_path", apkPath);
        values.put("odex_path", odexPath);
        values.put("odex_mtime", mtime);
        Log.d(TAG, "persist pkgName=" + pkg + " apkPath=" + apkPath
                + " oatPath=" + odexPath + " mtime=" + mtime);
        synchronized (current.dbLock) {
            current.db.insertWithOnConflict("managed_odex", null, values, SQLiteDatabase.CONFLICT_REPLACE);
        }
    }

    private void checkManagedOdexThenRecordDependency(String apkPath, String processName, int uid) {
        if (apkPath == null) return;
        Log.d(TAG, "checking odex for proc=" + processName + " uid=" + uid + " apk=" + apkPath);
        boolean managed = false;
        synchronized (dbLock) {
            try (Cursor cursor = db.query("managed_odex", new String[]{"odex_path", "odex_mtime"},
                    "apk_path = ?", new String[]{apkPath}, null, null, null)) {
                int pathColumn = cursor.getColumnIndex("odex_path");
                int mtimeColumn = cursor.getColumnIndex("odex_mtime");
                if (cursor.moveToNext()) {
                    File odex = new File(cursor.getString(pathColumn));
                    long mtime = cursor.getLong(mtimeColumn);
                    managed = odex.exists() && odex.lastModified() == mtime;
                    if (!odex.exists()) {
                        Log.d(TAG, "unmanaged dex: path not match, expected " + odex);
                    } else if (!managed) {
                        Log.d(TAG, "unmanaged dex: last modified time mismatch, expected="
                                + mtime + " got=" + odex.lastModified());
                    } else {
                        Log.d(TAG, "managed odex found");
                        Log.d(TAG, "odex is managed: " + odex);
                    }
                }
            }
        }

        if (!managed) {
            Log.d(TAG, "deleting unmanaged odex for " + apkPath);
            cleanupUnmanagedOutputs(apkPath);
        }
        executor.execute(() -> recordDependency(apkPath, processName, uid));
    }

    private void cleanupUnmanagedOutputs(String apkPath) {
        if (apkPath == null || apkPath.contains("..") || !apkPath.startsWith("/")) return;

        File apk = new File(apkPath);
        File parent = apk.exists() && apk.getName().endsWith(".apk") ? apk.getParentFile() : null;
        if (parent == null) return;

        if (apkPath.startsWith("/data/app/")) {
            for (String abi : ABIS) {
                deleteBySuffix(new File(parent, "oat/" + abi), null);
            }
        }

        String prefix = parent.getAbsolutePath().substring(1).replace('/', '@').replace('.', '@');
        for (String abi : ABIS) {
            deleteBySuffix(new File("/data/dalvik-cache/" + abi), prefix);
        }
    }

    private void deleteBySuffix(File dir, String prefix) {
        File[] files = dir.listFiles();
        if (files == null) return;
        String absolutePrefix = prefix == null ? null : dir.getAbsolutePath() + "/" + prefix;
        for (File file : files) {
            if (!file.exists()) continue;
            if (absolutePrefix != null && !file.getAbsolutePath().startsWith(absolutePrefix)) continue;
            String name = file.getName();
            for (String suffix : CLEAN_SUFFIXES) {
                if (name.endsWith(suffix)) {
                    Log.d(TAG, (prefix == null ? "deleteing unmanaged odex " : "deleted unmanaged oat ") + file);
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                    break;
                }
            }
        }
    }

    private void recordDependency(String apkPath, String processName, int uid) {
        Log.d(TAG, "recordDependency for proc=" + processName + " uid=" + uid + " apk=" + apkPath);
        String referee = apkPathToPackage(apkPath);
        if (referee == null) {
            Log.w(TAG, "no apk owner for proc=" + processName + " uid=" + uid + " apk=" + apkPath);
            return;
        }

        LinkedList<String> referers = new LinkedList<>();
        if (uid == 1000 && "system".equals(processName)) {
            referers.add("system");
        } else {
            try {
                String[] packages = getPackagesForUid(uid);
                if (packages != null) {
                    if (packages.length == 1) {
                        if (!referee.equals(packages[0])) referers.add(packages[0]);
                    } else {
                        int userId = uid / PackageService.PER_USER_RANGE;
                        for (String pkg : packages) {
                            if (pkg.equals(referee)) continue;
                            try {
                                if (PackageService.getPackageProcesses(pkg, userId).contains(processName)) {
                                    referers.add(pkg);
                                }
                            } catch (Throwable t) {
                                Log.e(TAG, "checkApkInternal: fetch process for p=" + processName + " u=" + uid, t);
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "getPackagesForUid " + uid, t);
            }
        }

        synchronized (dbLock) {
            for (String referer : referers) {
                ContentValues values = new ContentValues();
                values.put("referer", referer);
                values.put("referee", referee);
                db.insertWithOnConflict("pkg_dependency", null, values, SQLiteDatabase.CONFLICT_IGNORE);
            }
        }
        Log.d(TAG, "recordDependency: referee " + referee + " referers=" + referers);
    }

    private static String[] getPackagesForUid(int uid) throws RemoteException {
        IPackageManager pm = IPackageManager.Stub.asInterface(android.os.ServiceManager.getService("package"));
        return pm == null ? null : pm.getPackagesForUid(uid);
    }

    private static void setDex2OatFlags() {
        try {
            Log.i(TAG, "set dex2oat flags");
            Runtime.getRuntime()
                    .exec("resetprop dalvik.vm.dex2oat-flags --inline-max-code-units=0")
                    .waitFor();
        } catch (Throwable t) {
            Log.e(TAG, "set dex2oat flags", t);
        }
    }

    private static native boolean mountWrapper();

    private static native int nativeStart();

    private static native void unmountWrapper();
}
