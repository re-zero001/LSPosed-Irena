package io.github.libxposed.api;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.reflect.Member;

public interface XposedInterface$AfterHookCallback {
    @NonNull
    Member getMember();

    @Nullable
    Object getThisObject();

    @NonNull
    Object[] getArgs();

    @Nullable
    Object getResult();

    @Nullable
    Throwable getThrowable();

    boolean isSkipped();

    void setResult(@Nullable Object result);

    void setThrowable(@Nullable Throwable throwable);

    @Nullable
    default <T> T getExtra(@NonNull String key) {
        return null;
    }
}
