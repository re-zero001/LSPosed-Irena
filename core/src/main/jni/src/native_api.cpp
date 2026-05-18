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
 * Copyright (C) 2021 LSPosed Contributors
 */

//
// Created by kotori on 2/4/21.
//

#include "native_api.h"
#include "logging.h"
#include "symbol_cache.h"
#include "utils/hook_helper.hpp"
#include <sys/mman.h>
#include <sys/syscall.h>
#include <fcntl.h>
#include <unistd.h>
#include <dobby.h>
#include <algorithm>
#include <climits>
#include <cstdio>
#include <cstdlib>
#include <list>
#include <dlfcn.h>
#include <mutex>
#include <random>
#include <string>
#include <vector>
#include "native_util.h"
#include "elf_util.h"

#ifndef MREMAP_MAYMOVE
#define MREMAP_MAYMOVE 1
#endif

#ifndef MREMAP_FIXED
#define MREMAP_FIXED 2
#endif


/*
 * Module: define xposed_native file in /assets, each line is a .so file name
 * LSP: Hook do_dlopen, if any .so file matches the name above, try to call
 *      "native_init(void*)" function in target so with function pointer of "init" below.
 * Module: Call init function with the pointer of callback function.
 * LSP: Store the callback function pointer (multiple callback allowed) and return
 *      LsposedNativeAPIEntries struct.
 * Module: Since JNI is not yet available at that time, module can store the struct to somewhere else,
 *      and handle them in JNI_Onload or later.
 * Module: Do some MAGIC provided by LSPosed framework.
 * LSP: If any so loaded by target app, we will send a callback to the specific module callback function.
 *      But an exception is, if the target skipped dlopen and handle linker stuffs on their own, the
 *      callback will not work.
 */

using lsplant::operator""_sym;

namespace lspd {

    using lsplant::Hooker;
    std::list<NativeOnModuleLoaded> moduleLoadedCallbacks;
    std::list<std::string> moduleNativeLibs;
    std::mutex inlineHooksMutex;
    std::vector<void *> inlineHooks;

    struct LibArtTextMap {
        uintptr_t start;
        uintptr_t end;
        off_t offset;
        std::string path;
    };

    std::vector<void *> dirtyLibArtMappings;
    std::vector<LibArtTextMap> remappedLibArtTextMappings;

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

    std::unique_ptr<void, std::function<void(void *)>> protected_page(
            mmap(nullptr, 4096, PROT_READ | PROT_WRITE, MAP_ANONYMOUS | MAP_SHARED, -1, 0),
            [](void *ptr) { munmap(ptr, 4096); });

    bool Contains(std::string_view string, std::string_view part) {
        return string.find(part) != std::string_view::npos;
    }

    void *RemapFixed(void *old_address, size_t old_size, size_t new_size, void *new_address) {
        return reinterpret_cast<void *>(syscall(
                __NR_mremap,
                old_address,
                old_size,
                new_size,
                MREMAP_MAYMOVE | MREMAP_FIXED,
                new_address));
    }

    bool FindLibArtTextMap(void *address, LibArtTextMap &result) {
        FILE *maps = fopen("/proc/self/maps", "r");
        if (!maps) {
            return false;
        }

        const auto target = reinterpret_cast<uintptr_t>(address);
        char *line = nullptr;
        size_t line_size = 0;
        bool found = false;

        while (getline(&line, &line_size, maps) != -1) {
            unsigned long start = 0;
            unsigned long end = 0;
            unsigned long offset = 0;
            char perms[5] = {};
            char path[PATH_MAX] = {};
            if (sscanf(line, "%lx-%lx %4s %lx %*s %*s %4095s",
                       &start, &end, perms, &offset, path) < 5) {
                continue;
            }

            if (target < start || target >= end) {
                continue;
            }

            std::string_view path_view{path};
            if (perms[0] == 'r' && perms[2] == 'x' && Contains(path_view, "libart.so")) {
                result = {
                        .start = static_cast<uintptr_t>(start),
                        .end = static_cast<uintptr_t>(end),
                        .offset = static_cast<off_t>(offset),
                        .path = std::string(path_view),
                };
                found = true;
                break;
            }
        }

        free(line);
        fclose(maps);
        return found;
    }

    void RemapCleanLibArtText(const LibArtTextMap &mapping) {
        const auto size = mapping.end - mapping.start;
        if (size == 0) {
            return;
        }
        if (std::any_of(remappedLibArtTextMappings.begin(), remappedLibArtTextMappings.end(),
                        [&](const auto &item) {
                            return item.start == mapping.start && item.end == mapping.end;
                        })) {
            return;
        }

        int fd = open(mapping.path.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            LOGW("failed to open {} for libart text remap", mapping.path);
            return;
        }

        void *backup = mmap(nullptr, size, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (backup == MAP_FAILED) {
            LOGW("failed to reserve libart text backup");
            close(fd);
            return;
        }

        void *start = reinterpret_cast<void *>(mapping.start);
        if (RemapFixed(start, size, size, backup) == MAP_FAILED) {
            LOGW("failed to move dirty libart text mapping");
            munmap(backup, size);
            close(fd);
            return;
        }

        void *clean = mmap(start, size, PROT_READ | PROT_EXEC,
                           MAP_PRIVATE | MAP_FIXED, fd, mapping.offset);
        close(fd);
        if (clean == MAP_FAILED) {
            LOGW("failed to remap clean libart text mapping");
            RemapFixed(backup, size, size, start);
            return;
        }

        mprotect(backup, size, PROT_NONE);
        dirtyLibArtMappings.push_back(backup);
        remappedLibArtTextMappings.push_back(mapping);
        LOGD("remapped clean libart text mapping {} [{:#x}, {:#x})",
             mapping.path, mapping.start, mapping.end);
    }

    void RemapCleanLibArtTextMappings(const std::vector<void *> &hooks) {
        std::vector<LibArtTextMap> mappings;
        for (auto *hook: hooks) {
            LibArtTextMap mapping{};
            if (!FindLibArtTextMap(hook, mapping)) {
                continue;
            }
            if (std::none_of(mappings.begin(), mappings.end(), [&](const auto &item) {
                return item.start == mapping.start && item.end == mapping.end;
            })) {
                mappings.push_back(mapping);
            }
        }

        for (const auto &mapping: mappings) {
            RemapCleanLibArtText(mapping);
        }
    }

    int HookFunctionLocked(void *original, void *replace, void **backup) {
        std::lock_guard lock(inlineHooksMutex);
        return HookFunction(original, replace, backup);
    }

    int UnhookFunctionLocked(void *original) {
        std::lock_guard lock(inlineHooksMutex);
        return UnhookFunction(original);
    }

    void *HookAndTrackInlineHook(void *original, void *replace) {
        void *backup = nullptr;
        std::lock_guard lock(inlineHooksMutex);
        if (HookFunction(original, replace, &backup) != RS_SUCCESS) {
            return nullptr;
        }
        inlineHooks.push_back(original);
        return backup;
    }

    void *HookFunctionWithoutRecording(void *original, void *replace) {
        void *backup = nullptr;
        std::lock_guard lock(inlineHooksMutex);
        return HookFunction(original, replace, &backup) == RS_SUCCESS ? backup : nullptr;
    }

    bool UnhookTrackedInlineHook(void *original) {
        std::lock_guard lock(inlineHooksMutex);
        if (UnhookFunction(original) != RT_SUCCESS) {
            return false;
        }
        inlineHooks.erase(std::remove(inlineHooks.begin(), inlineHooks.end(), original), inlineHooks.end());
        return true;
    }

    void InvalidateInlineHooks() {
        std::vector<void *> hooks;
        {
            std::lock_guard lock(inlineHooksMutex);
            hooks = inlineHooks;
            for (auto it = inlineHooks.rbegin(); it != inlineHooks.rend(); ++it) {
                UnhookFunction(*it);
            }
            inlineHooks.clear();
        }
        RemapCleanLibArtTextMappings(hooks);
    }

    const auto[entries] = []() {
        auto *entries = new(protected_page.get()) NativeAPIEntries{
                .version = 2,
                .hookFunc = &HookFunctionLocked,
                .unhookFunc = &UnhookFunctionLocked,
        };

        mprotect(protected_page.get(), 4096, PROT_READ);
        return std::make_tuple(entries);
    }();

    void RegisterNativeLib(const std::string &library_name) {
        static bool initialized = []() {
            const auto &generated_names = GetGeneratedHookerNames();
            return InstallNativeAPI(lsplant::InitInfo{
                .inline_hooker = [](auto t, auto r) {
                    return HookFunctionWithoutRecording(t, r);
                },
                .inline_unhooker = [](auto t) {
                    return UnhookFunctionLocked(t) == RT_SUCCESS;
                },
                .art_symbol_resolver = [](auto symbol) {
                    return SandHook::ElfImg("/linker").getSymbAddress(symbol);
                },
                .art_symbol_prefix_resolver = [](auto symbol) {
                    return SandHook::ElfImg("/linker").getSymbPrefixFirstAddress(symbol);
                },
                .generated_class_name = generated_names.class_name,
                .generated_source_name = generated_names.source_name,
                .generated_field_name = generated_names.field_name,
            });
        }();
        if (!initialized) [[unlikely]] return;
        LOGD("native_api: Registered {}", library_name);
        moduleNativeLibs.push_back(library_name);
    }

    bool hasEnding(std::string_view fullString, std::string_view ending) {
        if (fullString.length() >= ending.length()) {
            return (0 == fullString.compare(fullString.length() - ending.length(), ending.length(),
                                            ending));
        }
        return false;
    }

    inline static auto do_dlopen_ = "__dl__Z9do_dlopenPKciPK17android_dlextinfoPKv"_sym.hook->*[]
            <lsplant::Backup auto backup>
            (const char* name, int flags, const void* extinfo, const void* caller_addr) static -> void* {
            void *handle = backup(name, flags, extinfo, caller_addr);
                std::string ns;
                if (name) {
                    ns = std::string(name);
                } else {
                    ns = "NULL";
                }
                LOGD("native_api: do_dlopen({})", ns);
                if (handle == nullptr) {
                    return nullptr;
                }
                for (std::string_view module_lib: moduleNativeLibs) {
                    // the so is a module so
                    if (hasEnding(ns, module_lib)) [[unlikely]] {
                        LOGD("Loading module native library {}", module_lib);
                        void *native_init_sym = dlsym(handle, "native_init");
                        if (native_init_sym == nullptr) [[unlikely]] {
                            LOGD("Failed to get symbol \"native_init\" from library {}",
                                 module_lib);
                            break;
                        }
                        auto native_init = reinterpret_cast<NativeInit>(native_init_sym);
                        auto *callback = native_init(entries);
                        if (callback) {
                            moduleLoadedCallbacks.push_back(callback);
                            // return directly to avoid module interaction
                            return handle;
                        }
                    }
                }

                // Callbacks
                for (auto &callback: moduleLoadedCallbacks) {
                    callback(name, handle);
                }
                return handle;
            };

    bool InstallNativeAPI(const lsplant::HookHandler &handler) {
        auto *do_dlopen_sym = SandHook::ElfImg("/linker").getSymbAddress(
                "__dl__Z9do_dlopenPKciPK17android_dlextinfoPKv");
        LOGD("InstallNativeAPI: {}", do_dlopen_sym);
        if (do_dlopen_sym) [[likely]] {
            handler(do_dlopen_);
            return true;
        }
        return false;
    }
}
