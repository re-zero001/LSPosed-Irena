package org.lsposed.lspd.service;

import static org.lsposed.lspd.service.ServiceManager.TAG;

import android.app.ActivityManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ServiceManager;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import org.lsposed.daemon.BuildConfig;

import java.lang.reflect.Field;
import java.util.Map;

public class BridgeService {

    static final int TRANSACTION_CODE = ('_' << 24) | ('L' << 16) | ('S' << 8) | 'P'; // 1598837584
    private static final String DESCRIPTOR = "LSPosed";
    private static final String SERVICE_NAME = "activity";
    private static final int MAX_SEND_ATTEMPTS = 3;
    private static final long RETRY_DELAY_MS = 1000L;

    enum ACTION {
        ACTION_UNKNOWN,
        ACTION_SEND_BINDER,
        ACTION_GET_BINDER,
    }

    public interface Listener {
        void onSystemServerRestarted();

        void onResponseFromBridgeService(boolean response);

        void onSystemServerDied();
    }

    private static IBinder serviceBinder = null;

    private static Listener listener;
    private static IBinder bridgeService;
    private static BridgeConnection bridgeConnection;
    private static Handler mainHandler;
    private static int sendGeneration;
    private static int restartNotifiedGeneration;

    private static void onBridgeDied(BridgeConnection deadConnection) {
        int generation;
        synchronized (BridgeService.class) {
            if (bridgeConnection != deadConnection) {
                return;
            }
            bridgeService = null;
            bridgeConnection = null;
            generation = ++sendGeneration;
        }

        Log.i(TAG, "service " + SERVICE_NAME + " is dead. ");
        deadConnection.unlink();

        try {
            //noinspection JavaReflectionMemberAccess DiscouragedPrivateApi
            Field field = ServiceManager.class.getDeclaredField("sServiceManager");
            field.setAccessible(true);
            field.set(null, null);

            //noinspection JavaReflectionMemberAccess DiscouragedPrivateApi
            field = ServiceManager.class.getDeclaredField("sCache");
            field.setAccessible(true);
            Object sCache = field.get(null);
            if (sCache instanceof Map) {
                //noinspection rawtypes
                ((Map) sCache).clear();
            }
            Log.i(TAG, "clear ServiceManager");

            //noinspection JavaReflectionMemberAccess DiscouragedPrivateApi
            field = ActivityManager.class.getDeclaredField("IActivityManagerSingleton");
            field.setAccessible(true);
            Object singleton = field.get(null);
            if (singleton != null) {
                //noinspection PrivateApi DiscouragedPrivateApi
                field = Class.forName("android.util.Singleton").getDeclaredField("mInstance");
                field.setAccessible(true);
                synchronized (singleton) {
                    field.set(singleton, null);
                }
            }
            Log.i(TAG, "clear ActivityManager");
        } catch (Throwable e) {
            Log.w(TAG, "clear ServiceManager: " + Log.getStackTraceString(e));
        }

        if (listener != null) {
            listener.onSystemServerDied();
        }
        scheduleSend(serviceBinder, true, 0, generation, 0);
    }

    // For service
    // This MUST run in main thread
    private static synchronized void sendToBridge(IBinder binder, boolean isRestart, int attempt, int generation) {
        assert Looper.myLooper() == Looper.getMainLooper();
        if (generation != sendGeneration) {
            return;
        }
        try {
            Os.seteuid(0);
        } catch (ErrnoException e) {
            Log.e(TAG, "seteuid 0", e);
        }
        try {
            if (bridgeService == null || !bridgeService.pingBinder()) {
                bridgeService = ServiceManager.getService(SERVICE_NAME);
            }
            if (bridgeService == null || !bridgeService.pingBinder()) {
                Log.i(TAG, "service " + SERVICE_NAME + " is not started, wait 1s.");
                scheduleSend(binder, isRestart, 0, generation, RETRY_DELAY_MS);
                return;
            }

            if (bridgeConnection == null || bridgeConnection.binder != bridgeService) {
                var oldConnection = bridgeConnection;
                if (oldConnection != null) {
                    oldConnection.unlink();
                }
                try {
                    var connection = new BridgeConnection(bridgeService);
                    bridgeService.linkToDeath(connection.recipient, 0);
                    bridgeConnection = connection;
                } catch (Throwable e) {
                    Log.w(TAG, "linkToDeath " + Log.getStackTraceString(e));
                    var snapshot = bridgeService;
                    bridgeService = null;
                    bridgeConnection = null;
                    scheduleSend(binder, isRestart || snapshot == null || !snapshot.isBinderAlive(), 0, generation, RETRY_DELAY_MS);
                    return;
                }
            }

            if (isRestart && listener != null && restartNotifiedGeneration != generation) {
                restartNotifiedGeneration = generation;
                listener.onSystemServerRestarted();
            }

            Parcel data = null;
            Parcel reply = null;
            boolean res;
            try {
                data = Parcel.obtain();
                reply = Parcel.obtain();
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(ACTION.ACTION_SEND_BINDER.ordinal());
                Log.v(TAG, "binder " + binder);
                data.writeStrongBinder(binder);
                res = bridgeService.transact(TRANSACTION_CODE, data, reply, 0);
                if (res) {
                    reply.readException();
                }
            } catch (Throwable e) {
                Log.e(TAG, "send binder " + Log.getStackTraceString(e));
                var snapshot = bridgeService;
                var connection = bridgeConnection;
                if (connection != null && connection.binder == snapshot) {
                    connection.unlink();
                }
                bridgeService = null;
                bridgeConnection = null;
                scheduleSend(binder, isRestart || snapshot == null || !snapshot.isBinderAlive(), 0, generation, RETRY_DELAY_MS);
                return;
            } finally {
                if (data != null) {
                    data.recycle();
                }
                if (reply != null) {
                    reply.recycle();
                }
            }

            if (!res && attempt + 1 < MAX_SEND_ATTEMPTS) {
                Log.w(TAG, "no response from bridge, retry in 1s");
                scheduleSend(binder, isRestart, attempt + 1, generation, RETRY_DELAY_MS);
                return;
            }

            if (listener != null && generation == sendGeneration) {
                listener.onResponseFromBridgeService(res);
            }
        } finally {
            try {
                if (!BuildConfig.DEBUG) {
                    Os.seteuid(1000);
                }
            } catch (ErrnoException e) {
                Log.e(TAG, "seteuid 1000", e);
            }
        }
    }

    private static synchronized void scheduleSend(IBinder binder, boolean isRestart, int attempt, int generation, long delayMillis) {
        if (binder == null || generation != sendGeneration) {
            return;
        }
        var handler = getMainHandler();
        var task = (Runnable) () -> sendToBridge(binder, isRestart, attempt, generation);
        if (delayMillis <= 0 && Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            handler.postDelayed(task, delayMillis);
        }
    }

    private static Handler getMainHandler() {
        if (mainHandler == null) {
            mainHandler = new Handler(Looper.getMainLooper());
        }
        return mainHandler;
    }

    public static synchronized void send(LSPosedService service, Listener listener) {
        BridgeService.listener = listener;
        BridgeService.serviceBinder = service.asBinder();
        var generation = ++sendGeneration;
        scheduleSend(serviceBinder, false, 0, generation, 0);
    }

    private static final class BridgeConnection {
        private final IBinder binder;
        private final IBinder.DeathRecipient recipient = () -> onBridgeDied(this);

        private BridgeConnection(IBinder binder) {
            this.binder = binder;
        }

        private void unlink() {
            try {
                binder.unlinkToDeath(recipient, 0);
            } catch (Throwable ignored) {
            }
        }
    }
}
