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
 * Copyright (C) 2020 EdXposed Contributors
 * Copyright (C) 2021 - 2022 LSPosed Contributors
 */

#include <fcntl.h>
#include <linux/fs.h>
#include <sys/mman.h>
#include <unistd.h>
#include <random>
#include <string>

#include "config_impl.h"
#include "elf_util.h"
#include "loader.h"
#include "magisk_loader.h"
#include "native_util.h"
#include "service.h"
#include "symbol_cache.h"
#include "utils/jni_helper.hpp"

using namespace lsplant;

static_assert(FS_IOC_SETFLAGS == LP_SELECT(0x40046602, 0x40086602));

namespace lspd {
    extern int *allowUnload;
    jboolean is_parasitic_manager = JNI_FALSE;

    constexpr int FIRST_ISOLATED_UID = 99000;
    constexpr int LAST_ISOLATED_UID = 99999;
    constexpr int FIRST_APP_ZYGOTE_ISOLATED_UID = 90000;
    constexpr int LAST_APP_ZYGOTE_ISOLATED_UID = 98999;
    constexpr int SHARED_RELRO_UID = 1037;
    constexpr int PER_USER_RANGE = 100000;

    static constexpr uid_t kAidInjected = INJECTED_AID;
    static constexpr uid_t kAidInet = 3003;

    struct GeneratedHookerNames {
        std::string class_name;
        std::string source_name;
        std::string field_name;
    };

    static std::string RandomJavaIdentifier(size_t length) {
        static constexpr char first_chars[] = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
        static constexpr char other_chars[] = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

        thread_local static std::mt19937 rng{std::random_device{}()};
        std::uniform_int_distribution<size_t> first_pick(0, sizeof(first_chars) - 2);
        std::uniform_int_distribution<size_t> other_pick(0, sizeof(other_chars) - 2);

        std::string out;
        out.reserve(length);
        out += first_chars[first_pick(rng)];
        for (size_t i = 1; i < length; ++i) {
            out += other_chars[other_pick(rng)];
        }
        return out;
    }

    static const GeneratedHookerNames &GetGeneratedHookerNames() {
        static const auto names = [] {
            auto package_prefix = RandomJavaIdentifier(8) + "." + RandomJavaIdentifier(8) + ".";
            return GeneratedHookerNames{
                    .class_name = package_prefix + RandomJavaIdentifier(12),
                    .source_name = RandomJavaIdentifier(12),
                    .field_name = RandomJavaIdentifier(10),
            };
        }();
        return names;
    }

    void MagiskLoader::LoadDex(JNIEnv *env, PreloadedDex &&dex) {
        auto classloader = JNI_FindClass(env, "java/lang/ClassLoader");
        auto getsyscl_mid = JNI_GetStaticMethodID(
                env, classloader, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
        auto sys_classloader = JNI_CallStaticObjectMethod(env, classloader, getsyscl_mid);
        if (!sys_classloader) [[unlikely]] {
            LOGE("getSystemClassLoader failed!!!");
            return;
        }
        auto in_memory_classloader = JNI_FindClass(env, "dalvik/system/InMemoryDexClassLoader");
        auto initMid = JNI_GetMethodID(env, in_memory_classloader, "<init>",
                                       "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
        auto byte_buffer_class = JNI_FindClass(env, "java/nio/ByteBuffer");
        auto dex_buffer = env->NewDirectByteBuffer(dex.data(), dex.size());
        if (auto my_cl = JNI_NewObject(env, in_memory_classloader, initMid,
                                       dex_buffer, sys_classloader)) {
            inject_class_loader_ = JNI_NewGlobalRef(env, my_cl);
        } else {
            LOGE("InMemoryDexClassLoader creation failed!!!");
            return;
        }

        env->DeleteLocalRef(dex_buffer);
    }

    std::string GetEntryClassName() {
        const auto &obfs_map = ConfigBridge::GetInstance()->obfuscation_map();
        static auto signature = obfs_map.at("org.lsposed.lspd.core.") + "Main";
        return signature;
    }

    void MagiskLoader::SetupEntryClass(JNIEnv *env) {
        if (auto entry_class = FindClassFromLoader(env, GetCurrentClassLoader(),
                                                   GetEntryClassName())) {
            entry_class_ = JNI_NewGlobalRef(env, entry_class);
        }
    }

    void
    MagiskLoader::OnNativeForkSystemServerPre(JNIEnv *env) {
        Service::instance()->InitService(env);
        setAllowUnload(skip_);
    }

    void
    MagiskLoader::OnNativeForkSystemServerPost(JNIEnv *env) {
        if (!skip_) {
            auto *instance = Service::instance();
            auto system_server_binder = instance->RequestSystemServerBinder(env);
            if (!system_server_binder) {
                LOGF("Failed to get system server binder, system server initialization failed.");
                return;
            }

            auto application_binder = instance->RequestApplicationBinderFromSystemServer(env, system_server_binder);

            // Call application_binder directly if application binder is available,
            // or we proxy the request from system server binder
            auto &&next_binder = application_binder ? application_binder : system_server_binder;
            const auto [dex_fd, size] = instance->RequestLSPDex(env, next_binder);
            auto obfs_map = instance->RequestObfuscationMap(env, next_binder);
            ConfigBridge::GetInstance()->obfuscation_map(std::move(obfs_map));
            LoadDex(env, PreloadedDex(dex_fd, size));
            close(dex_fd);
            instance->HookBridge(*this, env);
            const auto &generated_names = GetGeneratedHookerNames();

            // always inject into system server
            lsplant::InitInfo initInfo{
                .inline_hooker = [](auto t, auto r) {
                    void* bk = nullptr;
                    return HookFunction(t, r, &bk) == RS_SUCCESS ? bk : nullptr;
                },
                .inline_unhooker = [](auto t) {
                    return UnhookFunction(t) == RT_SUCCESS ;
                },
                .art_symbol_resolver = [](auto symbol) {
                    return GetArt()->getSymbAddress(symbol);
                },
                .art_symbol_prefix_resolver = [](auto symbol) {
                    return GetArt()->getSymbPrefixFirstAddress(symbol);
                },
                .generated_class_name = generated_names.class_name,
                .generated_source_name = generated_names.source_name,
                .generated_field_name = generated_names.field_name,
            };
            InitArtHooker(env, initInfo);
            InitHooks(env);
            SetupEntryClass(env);
            FindAndCall(env, "forkCommon",
                        "(ZLjava/lang/String;Ljava/lang/String;Landroid/os/IBinder;)V",
                        JNI_TRUE, JNI_NewStringUTF(env, "system"), nullptr, application_binder, is_parasitic_manager);
            GetArt(true);
        }
    }

    void MagiskLoader::OnNativeForkAndSpecializePre(JNIEnv *env,
                                               jint uid,
                                               jintArray &gids,
                                               jstring &nice_name,
                                               jboolean is_child_zygote,
                                               jstring app_data_dir) {
        jboolean is_manager = JNI_FALSE;
        if (uid == kAidInjected) {
            const JUTFString name(env, nice_name);
            if (name.get() == "org.lsposed.manager"sv) {
                int array_size = gids ? env->GetArrayLength(gids) : 0;
                auto region = std::make_unique<jint[]>(array_size + 1);
                auto *new_gids = env->NewIntArray(array_size + 1);
                if (gids) env->GetIntArrayRegion(gids, 0, array_size, region.get());
                region.get()[array_size] = kAidInet;
                env->SetIntArrayRegion(new_gids, 0, array_size + 1, region.get());
                if (gids) env->SetIntArrayRegion(gids, 0, 1, region.get() + array_size);
                gids = new_gids;
                nice_name = JNI_NewStringUTF(env, "com.android.shell").release();
                is_manager = JNI_TRUE;
            }
        }
        is_parasitic_manager = is_manager;
        Service::instance()->InitService(env);
        const auto app_id = uid % PER_USER_RANGE;
        JUTFString process_name(env, nice_name);
        skip_ = false;
        if (!skip_ && !app_data_dir) {
            LOGD("skip injecting into {} because it has no data dir", process_name.get());
            skip_ = true;
        }
        if (!skip_ && is_child_zygote) {
            skip_ = true;
            LOGD("skip injecting into {} because it's a child zygote", process_name.get());
        }

        if (!skip_ && ((app_id >= FIRST_ISOLATED_UID && app_id <= LAST_ISOLATED_UID) ||
                       (app_id >= FIRST_APP_ZYGOTE_ISOLATED_UID &&
                        app_id <= LAST_APP_ZYGOTE_ISOLATED_UID) ||
                       app_id == SHARED_RELRO_UID)) {
            skip_ = true;
            LOGI("skip injecting into {} because it's isolated", process_name.get());
        }
        if (!skip_ && !is_manager && process_name) {
            auto monitor_result = Service::instance()->RequestScopeStatusFromMonitor(process_name.get(), app_id, uid / PER_USER_RANGE);
            if (monitor_result == 0) {
                skip_ = true;
                LOGD("skip injecting into {} by monitor scope check", process_name.get());
            } else if (monitor_result < 0) {
                LOGD("monitor scope check unavailable for {}, fallback to binder", process_name.get());
            }
        }
        setAllowUnload(skip_);
    }

    void
    MagiskLoader::OnNativeForkAndSpecializePost(JNIEnv *env, jstring nice_name, jstring app_dir) {
        const JUTFString process_name(env, nice_name);
        auto *instance = Service::instance();
        if (is_parasitic_manager) nice_name = JNI_NewStringUTF(env, "org.lsposed.manager").release();
        auto binder = skip_ ? ScopedLocalRef<jobject>{env, nullptr}
                            : instance->RequestBinder(env, nice_name);
        if (binder) {
            const auto &generated_names = GetGeneratedHookerNames();
            lsplant::InitInfo initInfo{
                    .inline_hooker = [](auto t, auto r) {
                        return HookAndTrackInlineHook(t, r);
                    },
                    .inline_unhooker = [](auto t) {
                        return UnhookTrackedInlineHook(t);
                    },
                    .art_symbol_resolver = [](auto symbol){
                        return GetArt()->getSymbAddress(symbol);
                    },
                    .art_symbol_prefix_resolver = [](auto symbol) {
                        return GetArt()->getSymbPrefixFirstAddress(symbol);
                    },
                    .generated_class_name = generated_names.class_name,
                    .generated_source_name = generated_names.source_name,
                    .generated_field_name = generated_names.field_name,
            };
            auto [dex_fd, size] = instance->RequestLSPDex(env, binder);
            auto obfs_map = instance->RequestObfuscationMap(env, binder);
            ConfigBridge::GetInstance()->obfuscation_map(std::move(obfs_map));
            LoadDex(env, PreloadedDex(dex_fd, size));
            close(dex_fd);
            InitArtHooker(env, initInfo);
            InitHooks(env);
            SetupEntryClass(env);
            LOGD("Done prepare");
            auto should_invalidate_inline_hooks =
                    instance->ShouldInvalidateInlineHooks(env, binder, nice_name, getuid());
            FindAndCall(env, "forkCommon",
                        "(ZLjava/lang/String;Ljava/lang/String;Landroid/os/IBinder;)V",
                        JNI_FALSE, nice_name, app_dir, binder);
            if (should_invalidate_inline_hooks) {
                InvalidateInlineHooks();
            }
            LOGD("injected xposed into {}", process_name.get());
            setAllowUnload(false);
            GetArt(true);
        } else {
            auto context = Context::ReleaseInstance();
            auto service = Service::ReleaseInstance();
            GetArt(true);
            LOGD("skipped {}", process_name.get());
            setAllowUnload(true);
        }
    }

    void MagiskLoader::setAllowUnload(bool unload) {
        if (allowUnload) {
            *allowUnload = unload ? 1 : 0;
        }
    }
}  // namespace lspd
