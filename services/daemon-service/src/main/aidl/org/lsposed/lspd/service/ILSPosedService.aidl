package org.lsposed.lspd.service;

import org.lsposed.lspd.service.ILSPApplicationService;

interface ILSPosedService {
    ILSPApplicationService requestApplicationService(int uid, int pid, String processName, IBinder heartBeat);

    oneway void dispatchSystemServerContext(in IBinder activityThread, in IBinder activityToken, in IBinder systemServerAgent, String api);

    boolean preStartManager();

    boolean setManagerEnabled(boolean enabled);
}
