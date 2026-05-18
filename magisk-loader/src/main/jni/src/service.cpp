/*
 * This file is part of LSPosed.
 *
 * LSPosed is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * LSPosed is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with LSPosed.  If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (C) 2021 - 2022 LSPosed Contributors
 */

//
// Created by loves on 2/7/2021.
//

#include <dobby.h>
#include <thread>
#include <atomic>
#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <string>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include "loader.h"
#include "service.h"
#include "context.h"
#include "utils/jni_helper.hpp"
#include "symbol_cache.h"
#include "config_bridge.h"
#include "elf_util.h"

using namespace lsplant;

namespace lspd {
    std::unique_ptr<Service> Service::instance_ = std::make_unique<Service>();

    std::atomic<uint64_t> last_failed_id = ~0;
    constexpr const char *MONITOR_PATH = "/data/adb/lspd/monitor";
    constexpr uint8_t MONITOR_COMMAND_PING = 1;
    constexpr uint8_t MONITOR_COMMAND_SCOPE = 2;

    std::string ReadMonitorSocketName() {
        int fd;
        do {
            fd = open(MONITOR_PATH, O_RDONLY | O_CLOEXEC);
        } while (fd < 0 && errno == EINTR);
        if (fd < 0) {
            return {};
        }

        char buffer[sizeof(sockaddr_un::sun_path) - 1]{};
        std::string socket_name;
        while (socket_name.size() < sizeof(buffer)) {
            ssize_t count;
            do {
                count = read(fd, buffer, sizeof(buffer) - socket_name.size());
            } while (count < 0 && errno == EINTR);
            if (count <= 0) {
                break;
            }
            socket_name.append(buffer, static_cast<size_t>(count));
        }
        close(fd);
        return socket_name;
    }

    int ConnectMonitorSocket(std::string_view socket_name) {
        if (socket_name.empty()) {
            return -1;
        }

        int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd < 0) {
            return -1;
        }

        sockaddr_un address{};
        address.sun_family = AF_UNIX;
        if (socket_name.size() + 1 > sizeof(address.sun_path)) {
            close(fd);
            return -1;
        }
        address.sun_path[0] = '\0';
        memcpy(address.sun_path + 1, socket_name.data(), socket_name.size());
        auto address_length = static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + 1 + socket_name.size());
        int connect_result;
        do {
            connect_result = connect(fd, reinterpret_cast<sockaddr *>(&address), address_length);
        } while (connect_result < 0 && errno == EINTR);
        if (connect_result < 0) {
            close(fd);
            return -1;
        }
        return fd;
    }

    bool WriteAll(int fd, const void *data, size_t size) {
        auto bytes = static_cast<const char *>(data);
        while (size > 0) {
            ssize_t count;
            do {
                count = write(fd, bytes, size);
            } while (count < 0 && errno == EINTR);
            if (count <= 0) {
                return false;
            }
            bytes += count;
            size -= count;
        }
        return true;
    }

    bool ReadAll(int fd, void *data, size_t size) {
        auto bytes = static_cast<char *>(data);
        while (size > 0) {
            ssize_t count;
            do {
                count = read(fd, bytes, size);
            } while (count < 0 && errno == EINTR);
            if (count <= 0) {
                return false;
            }
            bytes += count;
            size -= count;
        }
        return true;
    }

    class IPCThreadState {
        static IPCThreadState* (*selfOrNullFn)();
        static pid_t (*getCallingPidFn)(IPCThreadState*);
        static uid_t (*getCallingUidFn)(IPCThreadState*);

    public:

        uint64_t getCallingId() {
            if (getCallingUidFn != nullptr && getCallingPidFn != nullptr) [[likely]] {
                auto pid = getCallingUidFn(this);
                auto uid = getCallingPidFn(this);
                return (static_cast<uint64_t>(uid) << 32) | pid;
            }
            return ~0;
        }

        static IPCThreadState* selfOrNull() {
            if (selfOrNullFn != nullptr) [[likely]] {
                return selfOrNullFn();
            }
            return nullptr;
        }

        static void Init(const SandHook::ElfImg *binder) {
            if (binder == nullptr) {
                LOGE("libbinder not found");
                return;
            }
            selfOrNullFn = reinterpret_cast<decltype(selfOrNullFn)>(
                    binder->getSymbAddress("_ZN7android14IPCThreadState10selfOrNullEv"));
            getCallingPidFn = reinterpret_cast<decltype(getCallingPidFn)>(
                    binder->getSymbAddress("_ZNK7android14IPCThreadState13getCallingPidEv"));
            getCallingUidFn = reinterpret_cast<decltype(getCallingUidFn)>(
                    binder->getSymbAddress("_ZNK7android14IPCThreadState13getCallingUidEv"));
            LOGI("libbinder selfOrNull {} getCallingPid {} getCallingUid {}", (void*) selfOrNullFn, (void*) getCallingPidFn, (void*) getCallingUidFn);
        }
    };

    IPCThreadState* (*IPCThreadState::selfOrNullFn)() = nullptr;
    uid_t (*IPCThreadState::getCallingUidFn)(IPCThreadState*) = nullptr;
    pid_t (*IPCThreadState::getCallingPidFn)(IPCThreadState*) = nullptr;

    jboolean
    Service::exec_transact_replace(jboolean *res, JNIEnv *env, [[maybe_unused]] jobject obj,
                                   va_list args) {
        va_list copy;
        va_copy(copy, args);
        auto code = va_arg(copy, jint);
        auto data_obj = va_arg(copy, jlong);
        auto reply_obj = va_arg(copy, jlong);
        auto flags = va_arg(copy, jint);
        va_end(copy);

        if (code == BRIDGE_TRANSACTION_CODE) [[unlikely]] {
            *res = JNI_CallStaticBooleanMethod(env, instance()->bridge_service_class_,
                                               instance()->exec_transact_replace_methodID_,
                                               obj, code, data_obj, reply_obj, flags);
            if (!*res) {
                auto self = IPCThreadState::selfOrNull();
                if (self != nullptr) {
                    auto id = self->getCallingId();
                    last_failed_id.store(id, std::memory_order_relaxed);
                }
            }
            return true;
        }
        return false;
    }

    jboolean
    Service::call_boolean_method_va_replace(JNIEnv *env, jobject obj, jmethodID methodId,
                                            va_list args) {
        bool need_skip = false;
        if (auto self = IPCThreadState::selfOrNull(); self != nullptr) {
            auto last = last_failed_id.load(std::memory_order_relaxed);
            auto current = self->getCallingId();
            need_skip = last == current;
        }
        if (!need_skip && methodId == instance()->exec_transact_backup_methodID_) [[unlikely]] {
            jboolean res = false;
            if (exec_transact_replace(&res, env, obj, args)) [[unlikely]] return res;
            // else fallback to backup
        }
        return instance()->call_boolean_method_va_backup_(env, obj, methodId, args);
    }

    void Service::InitService(JNIEnv *env) {
        if (initialized_) [[unlikely]] return;

        // ServiceManager
        if (auto service_manager_class = JNI_FindClass(env, "android/os/ServiceManager")) {
            service_manager_class_ = JNI_NewGlobalRef(env, service_manager_class);
        } else return;
        get_service_method_ = JNI_GetStaticMethodID(env, service_manager_class_, "getService",
                                                    "(Ljava/lang/String;)Landroid/os/IBinder;");
        if (!get_service_method_) return;

        // IBinder
        if (auto ibinder_class = JNI_FindClass(env, "android/os/IBinder")) {
            transact_method_ = JNI_GetMethodID(env, ibinder_class, "transact",
                                               "(ILandroid/os/Parcel;Landroid/os/Parcel;I)Z");
        } else return;

        if (auto binder_class = JNI_FindClass(env, "android/os/Binder")) {
            binder_class_ = JNI_NewGlobalRef(env, binder_class);
        } else return;
        binder_ctor_ = JNI_GetMethodID(env, binder_class_, "<init>", "()V");

        // Parcel
        if (auto parcel_class = JNI_FindClass(env, "android/os/Parcel")) {
            parcel_class_ = JNI_NewGlobalRef(env, parcel_class);
        } else return;
        data_size_method_ = JNI_GetMethodID(env, parcel_class_, "dataSize","()I");
        obtain_method_ = JNI_GetStaticMethodID(env, parcel_class_, "obtain",
                                               "()Landroid/os/Parcel;");
        recycleMethod_ = JNI_GetMethodID(env, parcel_class_, "recycle", "()V");
        write_interface_token_method_ = JNI_GetMethodID(env, parcel_class_, "writeInterfaceToken",
                                                        "(Ljava/lang/String;)V");
        write_int_method_ = JNI_GetMethodID(env, parcel_class_, "writeInt", "(I)V");
        write_string_method_ = JNI_GetMethodID(env, parcel_class_, "writeString",
                                               "(Ljava/lang/String;)V");
        write_strong_binder_method_ = JNI_GetMethodID(env, parcel_class_, "writeStrongBinder",
                                                      "(Landroid/os/IBinder;)V");
        read_exception_method_ = JNI_GetMethodID(env, parcel_class_, "readException", "()V");
        read_int_method_ = JNI_GetMethodID(env, parcel_class_, "readInt", "()I");
        read_long_method_ = JNI_GetMethodID(env, parcel_class_, "readLong", "()J");
        read_strong_binder_method_ = JNI_GetMethodID(env, parcel_class_, "readStrongBinder",
                                                     "()Landroid/os/IBinder;");
        read_string_method_ = JNI_GetMethodID(env, parcel_class_, "readString",
                                                     "()Ljava/lang/String;");
        read_file_descriptor_method_ = JNI_GetMethodID(env, parcel_class_, "readFileDescriptor",
                                                       "()Landroid/os/ParcelFileDescriptor;");
//        createStringArray_ = env->GetMethodID(parcel_class_, "createStringArray",
//                                              "()[Ljava/lang/String;");

        if (auto parcel_file_descriptor_class = JNI_FindClass(env, "android/os/ParcelFileDescriptor")) {
            parcel_file_descriptor_class_ = JNI_NewGlobalRef(env, parcel_file_descriptor_class);
        } else {
            LOGE("ParcelFileDescriptor not found");
            return;
        }
        detach_fd_method_ = JNI_GetMethodID(env, parcel_file_descriptor_class_, "detachFd", "()I");

        if (auto dead_object_exception_class = JNI_FindClass(env,
                                                             "android/os/DeadObjectException")) {
            deadObjectExceptionClass_ = JNI_NewGlobalRef(env, dead_object_exception_class);
        }
        initialized_ = true;
    }

    std::string GetBridgeServiceName() {
        const auto &obfs_map = ConfigBridge::GetInstance()->obfuscation_map();
        static auto signature = obfs_map.at("org.lsposed.lspd.service.") + "BridgeService";
        return signature;
    }

    void Service::HookBridge(const Context &context, JNIEnv *env) {
        static bool kHooked = false;
        // This should only be ran once, so unlikely
        if (kHooked) [[unlikely]] return;
        if (!initialized_) [[unlikely]] return;
        kHooked = true;
        if (auto bridge_service_class = context.FindClassFromCurrentLoader(env,
                                                                           GetBridgeServiceName()))
            bridge_service_class_ = JNI_NewGlobalRef(env, bridge_service_class);
        else {
            LOGE("server class not found");
            return;
        }

        constexpr const auto *hooker_sig = "(Landroid/os/IBinder;IJJI)Z";

        exec_transact_replace_methodID_ = JNI_GetStaticMethodID(env, bridge_service_class_,
                                                                "execTransact",
                                                                hooker_sig);
        if (!exec_transact_replace_methodID_) {
            LOGE("execTransact class not found");
            return;
        }

        auto binder_class = JNI_FindClass(env, "android/os/Binder");
        exec_transact_backup_methodID_ = JNI_GetMethodID(env, binder_class, "execTransact",
                                                         "(IJJI)Z");
        auto *setTableOverride = SandHook::ElfImg("/libart.so").getSymbAddress<void (*)(JNINativeInterface *)>(
                "_ZN3art9JNIEnvExt16SetTableOverrideEPK18JNINativeInterface");
        if (!setTableOverride) {
            LOGE("set table override not found");
        }
        memcpy(&native_interface_replace_, env->functions, sizeof(JNINativeInterface));

        call_boolean_method_va_backup_ = env->functions->CallBooleanMethodV;
        native_interface_replace_.CallBooleanMethodV = &call_boolean_method_va_replace;

        if (setTableOverride != nullptr) {
            setTableOverride(&native_interface_replace_);
        }
        if (auto activity_thread_class = JNI_FindClass(env, "android/app/IActivityManager$Stub")) {
            if (auto *set_activity_controller_field = JNI_GetStaticFieldID(env,
                                                                           activity_thread_class,
                                                                           "TRANSACTION_setActivityController",
                                                                           "I")) {
                SET_ACTIVITY_CONTROLLER_CODE = JNI_GetStaticIntField(env, activity_thread_class,
                                                                     set_activity_controller_field);
            }
        }

        auto &binder = lspd::GetLibBinder(false);
        IPCThreadState::Init(binder.get());
        lspd::GetLibBinder(true);

        LOGD("Done InitService");
    }

    ScopedLocalRef<jobject> Service::RequestBinder(JNIEnv *env, jstring nice_name) {
        if (!initialized_) [[unlikely]] {
            LOGE("Service not initialized");
            return {env, nullptr};
        }

        auto bridge_service_name = JNI_NewStringUTF(env, BRIDGE_SERVICE_NAME.data());
        auto bridge_service = JNI_CallStaticObjectMethod(env, service_manager_class_,
                                                         get_service_method_, bridge_service_name);
        if (!bridge_service) {
            LOGD("can't get {}", BRIDGE_SERVICE_NAME);
            return {env, nullptr};
        }

        auto heart_beat_binder = JNI_NewObject(env, binder_class_, binder_ctor_);

        auto data = JNI_CallStaticObjectMethod(env, parcel_class_, obtain_method_);
        auto reply = JNI_CallStaticObjectMethod(env, parcel_class_, obtain_method_);

        auto descriptor = JNI_NewStringUTF(env, BRIDGE_SERVICE_DESCRIPTOR.data());
        JNI_CallVoidMethod(env, data, write_interface_token_method_, descriptor);
        JNI_CallVoidMethod(env, data, write_int_method_, BRIDGE_ACTION_GET_BINDER);
        JNI_CallVoidMethod(env, data, write_string_method_, nice_name);
        JNI_CallVoidMethod(env, data, write_strong_binder_method_, heart_beat_binder);

        auto res = JNI_CallBooleanMethod(env, bridge_service, transact_method_,
                                         BRIDGE_TRANSACTION_CODE,
                                         data,
                                         reply, 0);

        ScopedLocalRef<jobject> service = {env, nullptr};
        if (res) {
            JNI_CallVoidMethod(env, reply, read_exception_method_);
            service = JNI_CallObjectMethod(env, reply, read_strong_binder_method_);
        }
        JNI_CallVoidMethod(env, data, recycleMethod_);
        JNI_CallVoidMethod(env, reply, recycleMethod_);
        if (service) {
            JNI_NewGlobalRef(env, heart_beat_binder);
        }

        return service;
    }

    bool Service::RequestStartBridgeFromMonitor() {
        auto socket_name = ReadMonitorSocketName();
        int fd = ConnectMonitorSocket(socket_name);
        if (fd < 0) {
            return false;
        }
        auto close_fd = [&fd]() { close(fd); };
        auto command = MONITOR_COMMAND_PING;
        uint8_t response = 0;
        auto ok = WriteAll(fd, &command, sizeof(command)) && ReadAll(fd, &response, sizeof(response));
        close_fd();
        return ok && response == 1;
    }

    int Service::RequestScopeStatusFromMonitor(std::string_view process_name, int app_id, int user_id) {
        auto socket_name = ReadMonitorSocketName();
        int fd = ConnectMonitorSocket(socket_name);
        if (fd < 0) {
            return -1;
        }
        auto close_fd = [&fd]() {
            close(fd);
            fd = -1;
        };
        auto fail = [&close_fd]() {
            close_fd();
            return -1;
        };

        auto process_name_length = static_cast<int32_t>(process_name.size());
        auto scope_id = static_cast<int32_t>(app_id);
        auto user = static_cast<int32_t>(user_id);
        auto command = MONITOR_COMMAND_SCOPE;
        if (!WriteAll(fd, &command, sizeof(command)) ||
            !WriteAll(fd, &process_name_length, sizeof(process_name_length)) ||
            !WriteAll(fd, process_name.data(), process_name.size()) ||
            !WriteAll(fd, &scope_id, sizeof(scope_id)) ||
            !WriteAll(fd, &user, sizeof(user))) {
            return fail();
        }

        uint8_t response = 0;
        if (!ReadAll(fd, &response, sizeof(response))) {
            return fail();
        }
        close_fd();
        return response == 1 ? 1 : 0;
    }

    bool Service::ShouldInvalidateInlineHooks(JNIEnv *env, const ScopedLocalRef<jobject> &binder,
                                              jstring process_name, uid_t uid) {
        if (!initialized_) [[unlikely]] {
            LOGE("Service not initialized");
            return false;
        }
        Wrapper wrapper{env, this};
        JNI_CallVoidMethod(env, wrapper.data, write_string_method_, process_name);
        JNI_CallVoidMethod(env, wrapper.data, write_int_method_, static_cast<jint>(uid));
        if (!wrapper.transact(binder, INVALIDATE_INLINE_HOOKS_TRANSACTION_CODE)) {
            return false;
        }
        return JNI_CallIntMethod(env, wrapper.reply, read_int_method_) != 0;
    }

    ScopedLocalRef<jobject> Service::RequestSystemServerBinder(JNIEnv *env) {
        if (!initialized_) [[unlikely]] {
            LOGE("Service not initialized");
            return {env, nullptr};
        }
        // Get the temporary bridge first; transaction 1 returns LSPSystemServerService.
        auto bridge_service_name = JNI_NewStringUTF(env, SYSTEM_SERVER_BRIDGE_SERVICE_NAME);
        ScopedLocalRef<jobject> system_server_binder{env, nullptr};
        for (int i = 0; i < 3; ++i) {
            if (i > 0) {
                RequestStartBridgeFromMonitor();
            }
            auto bridge_binder = JNI_CallStaticObjectMethod(env, service_manager_class_,
                                                            get_service_method_, bridge_service_name);
            if (bridge_binder) {
                Wrapper wrapper{env, this};
                if (wrapper.transact(bridge_binder, SYSTEM_SERVER_BRIDGE_TRANSACTION_GET_BINDER)) {
                    system_server_binder = JNI_CallObjectMethod(env, wrapper.reply, read_strong_binder_method_);
                }
            }
            if (system_server_binder) {
                LOGD("Got system server binder from bridge");
                break;
            }
            LOGI("Fail to get binder for system server, try again in 1s");
            using namespace std::chrono_literals;
            std::this_thread::sleep_for(1s);
        }
        if (!system_server_binder) {
            LOGW("Fail to get binder for system server");
            return {env, nullptr};
        }
        return system_server_binder;
    }

    ScopedLocalRef<jobject> Service::RequestApplicationBinderFromSystemServer(JNIEnv *env, const ScopedLocalRef<jobject> &system_server_binder) {
        auto heart_beat_binder = JNI_NewObject(env, binder_class_, binder_ctor_);
        Wrapper wrapper{env, this};

        JNI_CallVoidMethod(env, wrapper.data, write_int_method_, getuid());
        JNI_CallVoidMethod(env, wrapper.data, write_int_method_, getpid());
        JNI_CallVoidMethod(env, wrapper.data, write_string_method_, JNI_NewStringUTF(env, "system"));
        JNI_CallVoidMethod(env, wrapper.data, write_strong_binder_method_, heart_beat_binder);

        auto res = wrapper.transact(system_server_binder, BRIDGE_TRANSACTION_CODE);

        ScopedLocalRef<jobject> app_binder = {env, nullptr};
        if (res) {
            JNI_CallVoidMethod(env, wrapper.reply, read_exception_method_);
            app_binder = JNI_CallObjectMethod(env, wrapper.reply, read_strong_binder_method_);
        }
        if (app_binder) {
            JNI_NewGlobalRef(env, heart_beat_binder);
        }
        LOGD("app_binder: {}", static_cast<void*>(app_binder.get()));
        return app_binder;
    }

    std::tuple<int, size_t> Service::RequestLSPDex(JNIEnv *env, const ScopedLocalRef<jobject> &binder) {
        Wrapper wrapper{env, this};
        bool res = wrapper.transact(binder, DEX_TRANSACTION_CODE);
        if (!res) {
            LOGE("Service::RequestLSPDex: transaction failed?");
            return {-1, 0};
        }
        auto parcel_fd = JNI_CallObjectMethod(env, wrapper.reply, read_file_descriptor_method_);
        int fd = JNI_CallIntMethod(env, parcel_fd, detach_fd_method_);
        auto size = static_cast<size_t>(JNI_CallLongMethod(env, wrapper.reply, read_long_method_));
        LOGD("fd={}, size={}", fd, size);
        return {fd, size};
    }

    std::map<std::string, std::string>
    Service::RequestObfuscationMap(JNIEnv *env, const ScopedLocalRef<jobject> &binder) {
        std::map<std::string, std::string> ret;
        Wrapper wrapper{env, this};
        bool res = wrapper.transact(binder, OBFUSCATION_MAP_TRANSACTION_CODE);

        if (!res) {
            LOGE("Service::RequestObfuscationMap: transaction failed?");
            return ret;
        }
        auto size = JNI_CallIntMethod(env, wrapper.reply, read_int_method_);
        if (!size || (size & 1) == 1) {
            LOGW("Service::RequestObfuscationMap: invalid parcel size");
        }

        auto get_string = [this, &wrapper, &env]() -> std::string {
            auto s = JNI_Cast<jstring>(JNI_CallObjectMethod(env, wrapper.reply, read_string_method_));
            return JUTFString(s);
        };
        for (auto i = 0; i < size / 2; i++) {
            // DO NOT TOUCH, or value evaluates before key.
            auto &&key = get_string();
            ret[key] = get_string();
        }
#ifndef NDEBUG
        for (const auto &i: ret) {
            LOGD("{} => {}", i.first, i.second);
        }
#endif

        return ret;
    }
}  // namespace lspd
