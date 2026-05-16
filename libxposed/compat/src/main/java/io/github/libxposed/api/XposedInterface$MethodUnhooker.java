package io.github.libxposed.api;

import androidx.annotation.NonNull;

public interface XposedInterface$MethodUnhooker<T> {
    @NonNull
    T getOrigin();

    void unhook();
}
