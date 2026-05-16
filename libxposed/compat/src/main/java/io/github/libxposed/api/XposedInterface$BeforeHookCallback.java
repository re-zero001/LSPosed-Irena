package io.github.libxposed.api;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.reflect.Member;

public interface XposedInterface$BeforeHookCallback {
    @NonNull
    Member getMember();

    @Nullable
    Object getThisObject();

    @NonNull
    Object[] getArgs();

    void returnAndSkip(@Nullable Object result);

    void throwAndSkip(@Nullable Throwable throwable);

    default <T> void setExtra(@NonNull String key, @Nullable T value) {
        throw new UnsupportedOperationException("Callback extras are not supported");
    }
}
