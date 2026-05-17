package android.os;

import android.annotation.NonNull;
import android.annotation.Nullable;

import java.io.FileDescriptor;

public interface IBinder {

    boolean transact(int code, @NonNull Parcel data, @Nullable Parcel reply, int flags);

    @Nullable
    String getInterfaceDescriptor();

    boolean pingBinder();

    boolean isBinderAlive();

    @Nullable
    IInterface queryLocalInterface(@NonNull String descriptor);

    void dump(@NonNull FileDescriptor fd, @Nullable String[] args);

    void dumpAsync(@NonNull FileDescriptor fd, @Nullable String[] args);

    void shellCommand(@NonNull FileDescriptor in, @NonNull FileDescriptor out, @NonNull FileDescriptor err,
                      @NonNull String[] args, @Nullable ShellCallback callback,
                      @Nullable ResultReceiver resultReceiver);

    void linkToDeath(@NonNull DeathRecipient recipient, int flags);

    boolean unlinkToDeath(@NonNull DeathRecipient recipient, int flags);

    interface DeathRecipient {
        void binderDied();
    }
}
