package org.lsposed.lspd.impl;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.reflect.Executable;
import java.lang.reflect.Member;
import java.util.HashMap;
import java.util.Map;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface$AfterHookCallback;
import io.github.libxposed.api.XposedInterface$BeforeHookCallback;

final class ModernHookCallback implements XposedInterface$BeforeHookCallback, XposedInterface$AfterHookCallback {
    final Executable executable;
    Object thisObject;
    Object[] args;
    Object result;
    Throwable throwable;
    boolean skipped;
    private Map<String, Object> extras;

    ModernHookCallback(XposedInterface.Chain chain) {
        executable = chain.getExecutable();
        thisObject = chain.getThisObject();
        args = chain.getArgs().toArray();
    }

    @NonNull
    @Override
    public Member getMember() {
        return executable;
    }

    @Nullable
    @Override
    public Object getThisObject() {
        return thisObject;
    }

    @NonNull
    @Override
    public Object[] getArgs() {
        return args;
    }

    @Override
    public void returnAndSkip(@Nullable Object result) {
        this.result = result;
        throwable = null;
        skipped = true;
    }

    @Override
    public void throwAndSkip(@Nullable Throwable throwable) {
        result = null;
        this.throwable = throwable;
        skipped = true;
    }

    @Nullable
    @Override
    public Object getResult() {
        return result;
    }

    @Nullable
    @Override
    public Throwable getThrowable() {
        return throwable;
    }

    @Override
    public boolean isSkipped() {
        return skipped;
    }

    @Override
    public void setResult(@Nullable Object result) {
        this.result = result;
        throwable = null;
    }

    @Override
    public void setThrowable(@Nullable Throwable throwable) {
        result = null;
        this.throwable = throwable;
    }

    @Override
    public <T> void setExtra(@NonNull String key, @Nullable T value) {
        if (extras == null) {
            extras = new HashMap<>();
        }
        extras.put(key, value);
    }

    @Nullable
    @Override
    @SuppressWarnings("unchecked")
    public <T> T getExtra(@NonNull String key) {
        return extras == null ? null : (T) extras.get(key);
    }
}
