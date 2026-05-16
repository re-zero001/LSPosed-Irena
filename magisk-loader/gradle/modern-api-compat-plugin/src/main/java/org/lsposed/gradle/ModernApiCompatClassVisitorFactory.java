package org.lsposed.gradle;

import com.android.build.api.instrumentation.AsmClassVisitorFactory;
import com.android.build.api.instrumentation.ClassContext;
import com.android.build.api.instrumentation.ClassData;
import com.android.build.api.instrumentation.InstrumentationParameters;

import org.jspecify.annotations.NonNull;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.util.HashSet;
import java.util.Set;

public abstract class ModernApiCompatClassVisitorFactory
        implements AsmClassVisitorFactory<InstrumentationParameters.None> {

    @Override
    public boolean isInstrumentable(ClassData classData) {
        String className = classData.getClassName();
        return className.equals("io.github.libxposed.api.XposedInterface")
                || className.equals("io.github.libxposed.api.XposedModule")
                || className.equals("io.github.libxposed.api.XposedModuleInterface")
                || className.equals("io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam")
                || className.equals("io.github.libxposed.api.XposedModuleInterface$PackageLoadedParam");
    }

    @Override
    public @NonNull ClassVisitor createClassVisitor(ClassContext classContext, @NonNull ClassVisitor nextClassVisitor) {
        return switch (classContext.getCurrentClassData().getClassName()) {
            case "io.github.libxposed.api.XposedInterface" ->
                    new XposedInterfaceCompatVisitor(nextClassVisitor);
            case "io.github.libxposed.api.XposedModule" ->
                    new XposedModuleCompatVisitor(nextClassVisitor);
            case "io.github.libxposed.api.XposedModuleInterface" ->
                    new XposedModuleInterfaceCompatVisitor(nextClassVisitor);
            case "io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam",
                 "io.github.libxposed.api.XposedModuleInterface$PackageLoadedParam" ->
                    new PackageLoadedParamCompatVisitor(nextClassVisitor);
            default -> nextClassVisitor;
        };
    }

    private static final class Names {
        static final String XPOSED_INTERFACE = "io/github/libxposed/api/XposedInterface";
        static final String XPOSED_WRAPPER = "io/github/libxposed/api/XposedInterfaceWrapper";
        static final String XPOSED_MODULE_INTERFACE = "io/github/libxposed/api/XposedModuleInterface";
        static final String MODERN_API_COMPAT = "org/lsposed/lspd/impl/ModernApiCompat";
        static final String METHOD_UNHOOKER = "Lio/github/libxposed/api/XposedInterface$MethodUnhooker;";
        static final String MODULE_LOADED_PARAM = "Lio/github/libxposed/api/XposedModuleInterface$ModuleLoadedParam;";
        static final String PACKAGE_READY_PARAM = "Lio/github/libxposed/api/XposedModuleInterface$PackageReadyParam;";
        static final String PACKAGE_LOADED_PARAM = "Lio/github/libxposed/api/XposedModuleInterface$PackageLoadedParam;";
        static final String SYSTEM_SERVER_STARTING_PARAM = "Lio/github/libxposed/api/XposedModuleInterface$SystemServerStartingParam;";
        static final String SYSTEM_SERVER_LOADED_PARAM = "Lio/github/libxposed/api/XposedModuleInterface$SystemServerLoadedParam;";
    }

    private abstract static class CompatClassVisitor extends ClassVisitor {
        private final Set<String> methods = new HashSet<>();
        private final Set<String> fields = new HashSet<>();

        CompatClassVisitor(ClassVisitor next) {
            super(Opcodes.ASM9, next);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            methods.add(name + descriptor);
            return super.visitMethod(access, name, descriptor, signature, exceptions);
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            fields.add(name);
            return super.visitField(access, name, descriptor, signature, value);
        }

        final boolean hasMethod(String name, String descriptor) {
            return methods.contains(name + descriptor);
        }

        final void addIntField(String name, int value) {
            if (fields.contains(name)) {
                return;
            }
            FieldVisitor fieldVisitor = super.visitField(
                    Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                    name,
                    "I",
                    null,
                    value
            );
            if (fieldVisitor != null) {
                fieldVisitor.visitEnd();
            }
        }
    }

    private static final class XposedInterfaceCompatVisitor extends CompatClassVisitor {
        XposedInterfaceCompatVisitor(ClassVisitor next) {
            super(next);
        }

        @Override
        public void visitEnd() {
            addIntField("API", 100);
            addIntField("FRAMEWORK_PRIVILEGE_ROOT", 0);
            addIntField("FRAMEWORK_PRIVILEGE_CONTAINER", 1);
            addIntField("FRAMEWORK_PRIVILEGE_APP", 2);
            addIntField("FRAMEWORK_PRIVILEGE_EMBEDDED", 3);

            addHookMethod("hook", "(Ljava/lang/reflect/Method;Ljava/lang/Class;)" + Names.METHOD_UNHOOKER);
            addHookMethod("hook", "(Ljava/lang/reflect/Method;ILjava/lang/Class;)" + Names.METHOD_UNHOOKER);
            addHookMethod("hook", "(Ljava/lang/reflect/Constructor;Ljava/lang/Class;)" + Names.METHOD_UNHOOKER);
            addHookMethod("hook", "(Ljava/lang/reflect/Constructor;ILjava/lang/Class;)" + Names.METHOD_UNHOOKER);
            addHookMethod("hookClassInitializer", "(Ljava/lang/Class;Ljava/lang/Class;)" + Names.METHOD_UNHOOKER);
            addHookMethod("hookClassInitializer", "(Ljava/lang/Class;ILjava/lang/Class;)" + Names.METHOD_UNHOOKER);
            addExecutableMethod("deoptimize", "(Ljava/lang/reflect/Method;)Z");
            addExecutableMethod("deoptimize", "(Ljava/lang/reflect/Constructor;)Z");
            addCompatMethod(
                    "invokeOrigin",
                    "(Ljava/lang/reflect/Method;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                    "(L" + Names.XPOSED_INTERFACE + ";Ljava/lang/reflect/Method;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                    Opcodes.ARETURN
            );
            addCompatMethod(
                    "invokeOrigin",
                    "(Ljava/lang/reflect/Constructor;Ljava/lang/Object;[Ljava/lang/Object;)V",
                    "(L" + Names.XPOSED_INTERFACE + ";Ljava/lang/reflect/Constructor;Ljava/lang/Object;[Ljava/lang/Object;)V",
                    Opcodes.RETURN
            );
            addCompatMethod(
                    "invokeSpecial",
                    "(Ljava/lang/reflect/Method;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                    "(L" + Names.XPOSED_INTERFACE + ";Ljava/lang/reflect/Method;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                    Opcodes.ARETURN
            );
            addCompatMethod(
                    "invokeSpecial",
                    "(Ljava/lang/reflect/Constructor;Ljava/lang/Object;[Ljava/lang/Object;)V",
                    "(L" + Names.XPOSED_INTERFACE + ";Ljava/lang/reflect/Constructor;Ljava/lang/Object;[Ljava/lang/Object;)V",
                    Opcodes.RETURN
            );
            addCompatMethod(
                    "newInstanceOrigin",
                    "(Ljava/lang/reflect/Constructor;[Ljava/lang/Object;)Ljava/lang/Object;",
                    "(L" + Names.XPOSED_INTERFACE + ";Ljava/lang/reflect/Constructor;[Ljava/lang/Object;)Ljava/lang/Object;",
                    Opcodes.ARETURN
            );
            addCompatMethod(
                    "newInstanceSpecial",
                    "(Ljava/lang/reflect/Constructor;Ljava/lang/Class;[Ljava/lang/Object;)Ljava/lang/Object;",
                    "(L" + Names.XPOSED_INTERFACE + ";Ljava/lang/reflect/Constructor;Ljava/lang/Class;[Ljava/lang/Object;)Ljava/lang/Object;",
                    Opcodes.ARETURN
            );
            addCompatMethod("log", "(Ljava/lang/String;)V", "(L" + Names.XPOSED_INTERFACE + ";Ljava/lang/String;)V", Opcodes.RETURN);
            addCompatMethod(
                    "log",
                    "(Ljava/lang/String;Ljava/lang/Throwable;)V",
                    "(L" + Names.XPOSED_INTERFACE + ";Ljava/lang/String;Ljava/lang/Throwable;)V",
                    Opcodes.RETURN
            );
            addCompatMethod(
                    "parseDex",
                    "(Ljava/nio/ByteBuffer;Z)Ljava/lang/Object;",
                    "(L" + Names.XPOSED_INTERFACE + ";Ljava/nio/ByteBuffer;Z)Ljava/lang/Object;",
                    Opcodes.ARETURN
            );
            addCompatMethod(
                    "getApplicationInfo",
                    "()Landroid/content/pm/ApplicationInfo;",
                    "(L" + Names.XPOSED_INTERFACE + ";)Landroid/content/pm/ApplicationInfo;",
                    Opcodes.ARETURN
            );
            addCompatMethod("getFrameworkPrivilege", "()I", "(L" + Names.XPOSED_INTERFACE + ";)I", Opcodes.IRETURN);
            super.visitEnd();
        }

        private void addHookMethod(String name, String descriptor) {
            if (hasMethod(name, descriptor)) {
                return;
            }
            MethodVisitor methodVisitor = super.visitMethod(Opcodes.ACC_PUBLIC, name, descriptor, null, null);
            methodVisitor.visitCode();
            methodVisitor.visitVarInsn(Opcodes.ALOAD, 0);
            methodVisitor.visitVarInsn(Opcodes.ALOAD, 1);
            boolean hasPriority = descriptor.contains(";I");
            if (hasPriority) {
                methodVisitor.visitVarInsn(Opcodes.ILOAD, 2);
                methodVisitor.visitVarInsn(Opcodes.ALOAD, 3);
            } else {
                methodVisitor.visitIntInsn(Opcodes.BIPUSH, 50);
                methodVisitor.visitVarInsn(Opcodes.ALOAD, 2);
            }
            String executableDesc = descriptor.startsWith("(Ljava/lang/reflect/Method;")
                    ? "Ljava/lang/reflect/Method;"
                    : descriptor.startsWith("(Ljava/lang/reflect/Constructor;")
                    ? "Ljava/lang/reflect/Constructor;"
                    : "Ljava/lang/Class;";
            methodVisitor.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    Names.MODERN_API_COMPAT,
                    name,
                    "(L" + Names.XPOSED_INTERFACE + ";" + executableDesc + "ILjava/lang/Class;)" + Names.METHOD_UNHOOKER,
                    false
            );
            methodVisitor.visitInsn(Opcodes.ARETURN);
            methodVisitor.visitMaxs(4, hasPriority ? 4 : 3);
            methodVisitor.visitEnd();
        }

        private void addExecutableMethod(String name, String descriptor) {
            if (hasMethod(name, descriptor)) {
                return;
            }
            MethodVisitor methodVisitor = super.visitMethod(Opcodes.ACC_PUBLIC, name, descriptor, null, null);
            methodVisitor.visitCode();
            methodVisitor.visitVarInsn(Opcodes.ALOAD, 0);
            methodVisitor.visitVarInsn(Opcodes.ALOAD, 1);
            methodVisitor.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    Names.MODERN_API_COMPAT,
                    "deoptimize",
                    "(L" + Names.XPOSED_INTERFACE + ";Ljava/lang/reflect/Executable;)Z",
                    false
            );
            methodVisitor.visitInsn(Opcodes.IRETURN);
            methodVisitor.visitMaxs(2, 2);
            methodVisitor.visitEnd();
        }

        private void addCompatMethod(String name, String descriptor, String targetDescriptor, int returnOpcode) {
            if (hasMethod(name, descriptor)) {
                return;
            }
            MethodVisitor methodVisitor = super.visitMethod(Opcodes.ACC_PUBLIC, name, descriptor, null, null);
            methodVisitor.visitCode();
            methodVisitor.visitVarInsn(Opcodes.ALOAD, 0);
            int local = 1;
            for (Type type : Type.getArgumentTypes(descriptor)) {
                methodVisitor.visitVarInsn(type.getOpcode(Opcodes.ILOAD), local);
                local += type.getSize();
            }
            methodVisitor.visitMethodInsn(Opcodes.INVOKESTATIC, Names.MODERN_API_COMPAT, name, targetDescriptor, false);
            methodVisitor.visitInsn(returnOpcode);
            methodVisitor.visitMaxs(local, local);
            methodVisitor.visitEnd();
        }
    }

    private static final class XposedModuleCompatVisitor extends CompatClassVisitor {
        XposedModuleCompatVisitor(ClassVisitor next) {
            super(next);
        }

        @Override
        public void visitEnd() {
            String descriptor = "(L" + Names.XPOSED_INTERFACE + ";" + Names.MODULE_LOADED_PARAM + ")V";
            if (!hasMethod("<init>", descriptor)) {
                MethodVisitor methodVisitor = super.visitMethod(Opcodes.ACC_PUBLIC, "<init>", descriptor, null, null);
                methodVisitor.visitCode();
                methodVisitor.visitVarInsn(Opcodes.ALOAD, 0);
                methodVisitor.visitMethodInsn(Opcodes.INVOKESPECIAL, Names.XPOSED_WRAPPER, "<init>", "()V", false);
                methodVisitor.visitVarInsn(Opcodes.ALOAD, 0);
                methodVisitor.visitVarInsn(Opcodes.ALOAD, 1);
                methodVisitor.visitMethodInsn(
                        Opcodes.INVOKEVIRTUAL,
                        Names.XPOSED_WRAPPER,
                        "attachFramework",
                        "(L" + Names.XPOSED_INTERFACE + ";)V",
                        false
                );
                methodVisitor.visitInsn(Opcodes.RETURN);
                methodVisitor.visitMaxs(2, 3);
                methodVisitor.visitEnd();
            }
            super.visitEnd();
        }
    }

    private static final class XposedModuleInterfaceCompatVisitor extends CompatClassVisitor {
        XposedModuleInterfaceCompatVisitor(ClassVisitor next) {
            super(next);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            if (name.equals("onPackageReady") && descriptor.equals("(" + Names.PACKAGE_READY_PARAM + ")V")) {
                return null;
            }
            if (name.equals("onSystemServerStarting") && descriptor.equals("(" + Names.SYSTEM_SERVER_STARTING_PARAM + ")V")) {
                return null;
            }
            return super.visitMethod(access, name, descriptor, signature, exceptions);
        }

        @Override
        public void visitEnd() {
            addLifecycleBridge(
                    "onPackageReady",
                    "(" + Names.PACKAGE_READY_PARAM + ")V",
                    "(L" + Names.XPOSED_MODULE_INTERFACE + ";" + Names.PACKAGE_READY_PARAM + ")V"
            );
            addLifecycleBridge(
                    "onSystemServerStarting",
                    "(" + Names.SYSTEM_SERVER_STARTING_PARAM + ")V",
                    "(L" + Names.XPOSED_MODULE_INTERFACE + ";" + Names.SYSTEM_SERVER_STARTING_PARAM + ")V"
            );
            addEmptyMethod("onSystemServerLoaded", "(" + Names.SYSTEM_SERVER_LOADED_PARAM + ")V");
            super.visitEnd();
        }

        private void addLifecycleBridge(String name, String descriptor, String targetDescriptor) {
            MethodVisitor methodVisitor = super.visitMethod(Opcodes.ACC_PUBLIC, name, descriptor, null, null);
            methodVisitor.visitCode();
            methodVisitor.visitVarInsn(Opcodes.ALOAD, 0);
            methodVisitor.visitVarInsn(Opcodes.ALOAD, 1);
            methodVisitor.visitMethodInsn(Opcodes.INVOKESTATIC, Names.MODERN_API_COMPAT, name, targetDescriptor, false);
            methodVisitor.visitInsn(Opcodes.RETURN);
            methodVisitor.visitMaxs(2, 2);
            methodVisitor.visitEnd();
        }

        private void addEmptyMethod(String name, String descriptor) {
            if (hasMethod(name, descriptor)) {
                return;
            }
            MethodVisitor methodVisitor = super.visitMethod(Opcodes.ACC_PUBLIC, name, descriptor, null, null);
            methodVisitor.visitCode();
            methodVisitor.visitInsn(Opcodes.RETURN);
            methodVisitor.visitMaxs(0, 2);
            methodVisitor.visitEnd();
        }
    }

    private static final class PackageLoadedParamCompatVisitor extends CompatClassVisitor {
        PackageLoadedParamCompatVisitor(ClassVisitor next) {
            super(next);
        }

        @Override
        public void visitEnd() {
            String descriptor = "()Ljava/lang/ClassLoader;";
            if (!hasMethod("getClassLoader", descriptor)) {
                MethodVisitor methodVisitor = super.visitMethod(Opcodes.ACC_PUBLIC, "getClassLoader", descriptor, null, null);
                methodVisitor.visitCode();
                methodVisitor.visitVarInsn(Opcodes.ALOAD, 0);
                methodVisitor.visitMethodInsn(
                        Opcodes.INVOKESTATIC,
                        Names.MODERN_API_COMPAT,
                        "getClassLoader",
                        "(" + Names.PACKAGE_LOADED_PARAM + ")Ljava/lang/ClassLoader;",
                        false
                );
                methodVisitor.visitInsn(Opcodes.ARETURN);
                methodVisitor.visitMaxs(1, 1);
                methodVisitor.visitEnd();
            }
            super.visitEnd();
        }
    }
}
