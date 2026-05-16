package io.github.libxposed.api.errors;

public class XposedFrameworkError extends io.github.libxposed.api.error.XposedFrameworkError {
    public XposedFrameworkError(String message) {
        super(message);
    }

    public XposedFrameworkError(String message, Throwable cause) {
        super(message, cause);
    }

    public XposedFrameworkError(Throwable cause) {
        super(cause);
    }
}
