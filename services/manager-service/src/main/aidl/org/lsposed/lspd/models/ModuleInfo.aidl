package org.lsposed.lspd.models;

import android.content.pm.PackageInfo;

parcelable ModuleInfo {
    String packageName;
    String apkPath;
    int uid;
    int minVersion;
    int targetVersion;
    boolean legacy;
    boolean staticScope;
    PackageInfo packageInfo;
    String[] scopeList;
    int[] installedUsers;
    int[] enabledUsers;
}
