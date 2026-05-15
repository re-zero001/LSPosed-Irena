package org.lsposed.lspd;

import org.lsposed.lspd.models.ModuleInfo;

interface ILSPManagerDispatchService {
    oneway void onModuleChanged(String packageName, int userId, boolean removed, in ModuleInfo moduleInfo) = 2;

    oneway void onUserChanged(int userId) = 3;

    oneway void onConfigChanged() = 4;
}
