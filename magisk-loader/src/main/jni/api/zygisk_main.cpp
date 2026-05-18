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

#include <sys/socket.h>
#include <fcntl.h>
#include <dlfcn.h>
#include <sys/mman.h>
#include <cerrno>
#include <cstdint>
#include <unistd.h>

#include "zygisk.h"
#include "logging.h"
#include "loader.h"
#include "config_impl.h"
#include "magisk_loader.h"
#include "service.h"
#include "symbol_cache.h"

namespace lspd {
    int allow_unload = 0;
    int *allowUnload = &allow_unload;

    namespace {
        constexpr uint8_t COMPANION_COMMAND_START_SYSTEM_SERVER_BRIDGE = 1;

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

    }

    void CompanionHandler(int client) {
        uint8_t command = 0;
        if (!ReadAll(client, &command, sizeof(command))) {
            close(client);
            return;
        }

        uint8_t response = 0;
        if (command == COMPANION_COMMAND_START_SYSTEM_SERVER_BRIDGE) {
            response = Service::instance()->RequestStartBridgeFromMonitor() ? 1 : 0;
        }
        WriteAll(client, &response, sizeof(response));
        close(client);
    }

    class ZygiskModule : public zygisk::ModuleBase {
        JNIEnv *env_;
        zygisk::Api *api_;

        bool requestStartBridgeFromCompanion() {
            int fd = api_->connectCompanion();
            if (fd < 0) {
                return false;
            }

            auto command = COMPANION_COMMAND_START_SYSTEM_SERVER_BRIDGE;
            uint8_t response = 0;
            auto ok = WriteAll(fd, &command, sizeof(command)) &&
                      ReadAll(fd, &response, sizeof(response));
            close(fd);
            return ok && response == 1;
        }

        void onLoad(zygisk::Api *api, JNIEnv *env) override {
            env_ = env;
            api_ = api;
            MagiskLoader::Init();
            ConfigImpl::Init();
        }

        void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
            MagiskLoader::GetInstance()->OnNativeForkAndSpecializePre(
                    env_, args->uid, args->gids, args->nice_name,
                    args->is_child_zygote ? *args->is_child_zygote : false, args->app_data_dir);
        }

        void postAppSpecialize(const zygisk::AppSpecializeArgs *args) override {
            MagiskLoader::GetInstance()->OnNativeForkAndSpecializePost(env_, args->nice_name, args->app_data_dir);
            if (*allowUnload) api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
        }

        void preServerSpecialize([[maybe_unused]] zygisk::ServerSpecializeArgs *args) override {
            MagiskLoader::GetInstance()->OnNativeForkSystemServerPre(env_);
            if (!requestStartBridgeFromCompanion()) {
                LOGW("Fail to request daemon to start bridge from companion");
            }
        }

        void postServerSpecialize([[maybe_unused]] const zygisk::ServerSpecializeArgs *args) override {
            if (__system_property_find("ro.vendor.product.ztename")) {
                auto *process = env_->FindClass("android/os/Process");
                auto *set_argv0 = env_->GetStaticMethodID(process, "setArgV0",
                                                          "(Ljava/lang/String;)V");
                auto *name = env_->NewStringUTF("system_server");
                env_->CallStaticVoidMethod(process, set_argv0, name);
                env_->DeleteLocalRef(name);
                env_->DeleteLocalRef(process);
            }
            MagiskLoader::GetInstance()->OnNativeForkSystemServerPost(env_);
            if (*allowUnload) api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
        }
    };
} //namespace lspd

REGISTER_ZYGISK_MODULE(lspd::ZygiskModule);
REGISTER_ZYGISK_COMPANION(lspd::CompanionHandler);
