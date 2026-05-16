package org.lsposed.lspd.impl;

import android.util.Log;

import androidx.annotation.NonNull;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface$AfterHookCallback;
import io.github.libxposed.api.XposedInterface$BeforeHookCallback;
import io.github.libxposed.api.annotations.AfterInvocation;
import io.github.libxposed.api.annotations.BeforeInvocation;

final class ModernHookerAdapter implements XposedInterface.Hooker {
    private final XposedInterface context;
    private final Method beforeInvocation;
    private final Method afterInvocation;
    private final int beforeParams;
    private final int afterParams;

    ModernHookerAdapter(XposedInterface context, Class<?> hookerClass) {
        this.context = context;
        var callbacks = parseCallbacks(hookerClass);
        beforeInvocation = callbacks.beforeInvocation;
        afterInvocation = callbacks.afterInvocation;
        beforeParams = beforeInvocation == null ? 0 : beforeInvocation.getParameterCount();
        afterParams = afterInvocation == null ? 0 : afterInvocation.getParameterCount();
    }

    @Override
    public Object intercept(@NonNull XposedInterface.Chain chain) throws Throwable {
        var callback = new ModernHookCallback(chain);
        Object beforeContext = null;
        if (beforeInvocation != null) {
            try {
                beforeContext = beforeParams == 0
                        ? beforeInvocation.invoke(null)
                        : beforeInvocation.invoke(null, callback);
            } catch (Throwable t) {
                logHookerException(t);
                callback.setResult(null);
                callback.skipped = false;
            }
        }

        if (!callback.skipped) {
            try {
                callback.setResult(chain.proceedWith(callback.thisObject, callback.args));
            } catch (Throwable t) {
                callback.setThrowable(t);
            }
        }

        var lastResult = callback.getResult();
        var lastThrowable = callback.getThrowable();
        if (afterInvocation != null) {
            try {
                if (afterParams == 0) {
                    afterInvocation.invoke(null);
                } else if (afterParams == 1) {
                    afterInvocation.invoke(null, callback);
                } else {
                    afterInvocation.invoke(null, callback, beforeContext);
                }
            } catch (Throwable t) {
                logHookerException(t);
                if (lastThrowable == null) {
                    callback.setResult(lastResult);
                } else {
                    callback.setThrowable(lastThrowable);
                }
            }
        }

        var throwable = callback.getThrowable();
        if (throwable != null) {
            throw throwable;
        }
        return callback.getResult();
    }

    private void logHookerException(Throwable throwable) {
        if (throwable instanceof InvocationTargetException e && e.getCause() != null) {
            throwable = e.getCause();
        }
        context.log(Log.ERROR, "ModernHookerAdapter", "Exception in hooker", throwable);
    }

    private static HookerCallbacks parseCallbacks(Class<?> hookerClass) {
        Method before = null;
        Method after = null;
        var requiredModifiers = Modifier.PUBLIC | Modifier.STATIC;
        for (var method : hookerClass.getDeclaredMethods()) {
            var modifiers = method.getModifiers();
            if ((modifiers & requiredModifiers) != requiredModifiers) {
                continue;
            }
            if ((method.getName().equals("before") || method.getAnnotation(BeforeInvocation.class) != null)
                    && isValidBefore(method)) {
                if (before != null) {
                    throw new IllegalArgumentException("More than one valid before callback in " + hookerClass);
                }
                before = method;
            }
            if ((method.getName().equals("after") || method.getAnnotation(AfterInvocation.class) != null)
                    && isValidAfter(method)) {
                if (after != null) {
                    throw new IllegalArgumentException("More than one valid after callback in " + hookerClass);
                }
                after = method;
            }
        }
        if (before == null && after == null) {
            throw new IllegalArgumentException("No valid before or after callback in " + hookerClass);
        }
        if (before != null && after != null) {
            var beforeReturn = before.getReturnType();
            var afterParams = after.getParameterTypes();
            if (beforeReturn != void.class && afterParams.length == 2 && !beforeReturn.equals(afterParams[1])) {
                throw new IllegalArgumentException("before and after callback types do not match in " + hookerClass);
            }
        }
        if (before != null) before.setAccessible(true);
        if (after != null) after.setAccessible(true);
        return new HookerCallbacks(before, after);
    }

    private static boolean isValidBefore(Method method) {
        var params = method.getParameterTypes();
        return params.length == 0 || params.length == 1 && params[0].equals(XposedInterface$BeforeHookCallback.class);
    }

    private static boolean isValidAfter(Method method) {
        if (method.getReturnType() != void.class) {
            return false;
        }
        var params = method.getParameterTypes();
        return params.length == 0 || (params.length == 1 || params.length == 2)
                && params[0].equals(XposedInterface$AfterHookCallback.class);
    }

    private record HookerCallbacks(Method beforeInvocation, Method afterInvocation) {
    }
}
