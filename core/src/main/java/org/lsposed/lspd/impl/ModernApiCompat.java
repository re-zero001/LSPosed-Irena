package org.lsposed.lspd.impl;

import android.content.pm.ApplicationInfo;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface$MethodUnhooker;
import io.github.libxposed.api.XposedModuleInterface;
import io.github.libxposed.api.XposedModuleInterface$SystemServerLoadedParam;

public final class ModernApiCompat {
    public static final int FRAMEWORK_PRIVILEGE_ROOT = 0;
    private static final Set<XposedModuleInterface> compatModules =
            Collections.newSetFromMap(new WeakHashMap<>());

    private ModernApiCompat() {
    }

    static void markCompatModule(XposedModuleInterface module) {
        synchronized (compatModules) {
            compatModules.add(module);
        }
    }

    static boolean isCompatModule(XposedModuleInterface module) {
        synchronized (compatModules) {
            return compatModules.contains(module);
        }
    }

    @NonNull
    public static XposedInterface$MethodUnhooker<Method> hook(
            @NonNull XposedInterface context,
            @NonNull Method origin,
            int priority,
            @NonNull Class<?> hooker
    ) {
        return hookExecutable(context, origin, priority, hooker);
    }

    @NonNull
    public static <T> XposedInterface$MethodUnhooker<Constructor<T>> hook(
            @NonNull XposedInterface context,
            @NonNull Constructor<T> origin,
            int priority,
            @NonNull Class<?> hooker
    ) {
        return hookExecutable(context, origin, priority, hooker);
    }

    @NonNull
    public static <T> XposedInterface$MethodUnhooker<Constructor<T>> hookClassInitializer(
            @NonNull XposedInterface context,
            @NonNull Class<T> origin,
            int priority,
            @NonNull Class<?> hooker
    ) {
        try {
            var handle = context.hookClassInitializer(origin)
                    .setPriority(priority)
                    .intercept(new ModernHookerAdapter(context, hooker));
            return new MethodUnhookerImpl<>(handle);
        } catch (io.github.libxposed.api.error.HookFailedError e) {
            throw new io.github.libxposed.api.errors.HookFailedError(e);
        }
    }

    private static <T extends Executable> XposedInterface$MethodUnhooker<T> hookExecutable(
            XposedInterface context,
            T origin,
            int priority,
            Class<?> hooker
    ) {
        try {
            var handle = context.hook(origin)
                    .setPriority(priority)
                    .intercept(new ModernHookerAdapter(context, hooker));
            return new MethodUnhookerImpl<>(handle);
        } catch (io.github.libxposed.api.error.HookFailedError e) {
            throw new io.github.libxposed.api.errors.HookFailedError(e);
        }
    }

    public static boolean deoptimize(@NonNull XposedInterface context, @NonNull Executable executable) {
        return context.deoptimize(executable);
    }

    @Nullable
    public static Object invokeOrigin(@NonNull XposedInterface context, @NonNull Method method,
                                      @Nullable Object thisObject, Object[] args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
        return context.getInvoker(method)
                .setType(XposedInterface.Invoker.Type.ORIGIN)
                .invoke(thisObject, args);
    }

    public static <T> void invokeOrigin(@NonNull XposedInterface context, @NonNull Constructor<T> constructor,
                                        @NonNull T thisObject, Object[] args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
        context.getInvoker(constructor)
                .setType(XposedInterface.Invoker.Type.ORIGIN)
                .invoke(thisObject, args);
    }

    @Nullable
    public static Object invokeSpecial(@NonNull XposedInterface context, @NonNull Method method,
                                       @NonNull Object thisObject, Object[] args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
        return context.getInvoker(method)
                .setType(XposedInterface.Invoker.Type.ORIGIN)
                .invokeSpecial(thisObject, args);
    }

    public static <T> void invokeSpecial(@NonNull XposedInterface context, @NonNull Constructor<T> constructor,
                                         @NonNull T thisObject, Object[] args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
        context.getInvoker(constructor)
                .setType(XposedInterface.Invoker.Type.ORIGIN)
                .invokeSpecial(thisObject, args);
    }

    @NonNull
    public static <T> T newInstanceOrigin(@NonNull XposedInterface context, @NonNull Constructor<T> constructor,
                                          Object[] args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException, InstantiationException {
        return context.getInvoker(constructor)
                .setType(XposedInterface.Invoker.Type.ORIGIN)
                .newInstance(args);
    }

    @NonNull
    public static <T, U> U newInstanceSpecial(@NonNull XposedInterface context,
                                              @NonNull Constructor<T> constructor,
                                              @NonNull Class<U> subClass,
                                              Object[] args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException, InstantiationException {
        return context.getInvoker(constructor)
                .setType(XposedInterface.Invoker.Type.ORIGIN)
                .newInstanceSpecial(subClass, args);
    }

    public static void log(@NonNull XposedInterface context, @NonNull String message) {
        context.log(Log.INFO, null, message);
    }

    public static void log(@NonNull XposedInterface context, @NonNull String message,
                           @NonNull Throwable throwable) {
        context.log(Log.ERROR, null, message, throwable);
    }

    @Nullable
    public static Object parseDex(@NonNull XposedInterface context, @NonNull ByteBuffer dexData,
                                  boolean includeAnnotations) throws IOException {
        throw new UnsupportedOperationException("DexParser is not supported");
    }

    @NonNull
    public static ApplicationInfo getApplicationInfo(@NonNull XposedInterface context) {
        return context.getModuleApplicationInfo();
    }

    public static int getFrameworkPrivilege(@NonNull XposedInterface context) {
        return FRAMEWORK_PRIVILEGE_ROOT;
    }

    public static void onPackageReady(@NonNull XposedModuleInterface module,
                                      @NonNull XposedModuleInterface.PackageReadyParam param) {
        if (isCompatModule(module)) {
            module.onPackageLoaded(param);
        }
    }

    public static void onSystemServerStarting(@NonNull XposedModuleInterface module,
                                              @NonNull XposedModuleInterface.SystemServerStartingParam param) {
        if (isCompatModule(module)) {
            try {
                var callback = module.getClass().getMethod(
                        "onSystemServerLoaded",
                        XposedModuleInterface$SystemServerLoadedParam.class
                );
                callback.invoke(module, new XposedModuleInterface$SystemServerLoadedParam() {
                    @NonNull
                    @Override
                    public ClassLoader getClassLoader() {
                        return param.getClassLoader();
                    }
                });
            } catch (NoSuchMethodException ignored) {
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }
    }

    @NonNull
    public static ClassLoader getClassLoader(@NonNull XposedModuleInterface.PackageLoadedParam param) {
        if (param instanceof XposedModuleInterface.PackageReadyParam readyParam) {
            return readyParam.getClassLoader();
        }
        return param.getDefaultClassLoader();
    }

    private static final class MethodUnhookerImpl<T extends Executable> implements XposedInterface$MethodUnhooker<T> {
        private final XposedInterface.HookHandle handle;

        private MethodUnhookerImpl(XposedInterface.HookHandle handle) {
            this.handle = handle;
        }

        @NonNull
        @Override
        @SuppressWarnings("unchecked")
        public T getOrigin() {
            return (T) handle.getExecutable();
        }

        @Override
        public void unhook() {
            handle.unhook();
        }
    }
}
