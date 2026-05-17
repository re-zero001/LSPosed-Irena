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
 * Copyright (C) 2023 LSPosed Contributors
 */

#define LOG_TAG "LSPosedDex2Oat"

#include <algorithm>
#include <cerrno>
#include <climits>
#include <cstdio>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <grp.h>
#include <jni.h>
#include <linux/memfd.h>
#include <pthread.h>
#include <sched.h>
#include <string>
#include <sys/mount.h>
#include <sys/resource.h>
#include <sys/sendfile.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <unistd.h>
#include <vector>

#include "logging.h"

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif

namespace {

enum class AbiKind {
    k32,
    k64,
};

struct FdRecord {
    int original_fd;
    int received_fd;
};

struct Request {
    int client_fd = -1;
    pid_t peer_pid = -1;
    uid_t peer_uid = -1;
    gid_t peer_gid = -1;

    std::vector<gid_t> groups;
    std::vector<std::string> argv;
    std::vector<std::string> envp;
    std::vector<FdRecord> fds;

    std::string stock_path;
    std::string peer_cwd;
    dev_t wrapper_dev = 0;
    ino_t wrapper_ino = 0;
    int preload_fd = -1;
    AbiKind abi = AbiKind::k64;
    std::string apk_path;
    std::string odex_path;
    std::string real_odex_path;
    bool should_noinline = true;
    bool owned_preload_fd = false;
};

static JavaVM *g_vm = nullptr;
static jclass g_dex2oat_service_class = nullptr;
static jmethodID g_is_noinline_needed = nullptr;
static jmethodID g_record_dex2oat = nullptr;
static int g_listen_fd = -1;
static int g_preload32_fd = -1;
static int g_preload64_fd = -1;
static AbiKind g_runtime_dex2oat_abi = AbiKind::k64;
static AbiKind g_runtime_dex2oatd_abi = AbiKind::k64;

static constexpr const char *kWrapperPath = "/data/adb/modules/zygisk_lsposed/bin/dex2oat";
static constexpr const char *kPreload32 = "/data/adb/modules/zygisk_lsposed/lib/libpreload32.so";
static constexpr const char *kPreload64 = "/data/adb/modules/zygisk_lsposed/lib/libpreload64.so";
static constexpr const char *kDex2OatContext = "u:r:dex2oat:s0";
static constexpr const char *kSystemFileContext = "u:object_r:system_file:s0";
static constexpr size_t kSocketNameMaxLen = 40;

static bool read_all(int fd, void *buf, size_t size) {
    char *p = static_cast<char *>(buf);
    while (size != 0) {
        ssize_t n = read(fd, p, size);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        p += n;
        size -= static_cast<size_t>(n);
    }
    return true;
}

static bool write_all(int fd, const void *buf, size_t size) {
    const char *p = static_cast<const char *>(buf);
    while (size != 0) {
        ssize_t n = write(fd, p, size);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        p += n;
        size -= static_cast<size_t>(n);
    }
    return true;
}

static bool read_i32(int fd, int32_t *out) {
    return read_all(fd, out, sizeof(*out));
}

static bool send_i32_no_signal(int fd, int32_t value) {
    const char *p = reinterpret_cast<const char *>(&value);
    size_t size = sizeof(value);
    while (size != 0) {
        ssize_t n = send(fd, p, size, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        p += n;
        size -= static_cast<size_t>(n);
    }
    return true;
}

static void append_reverse_hex(uint64_t value, std::string *out) {
    static constexpr char kHex[] = "0123456789abcdef";
    while (value != 0 && out->size() < kSocketNameMaxLen) {
        out->push_back(kHex[value & 0xfu]);
        value >>= 4;
    }
}

static bool build_socket_name(const char *path, std::string *out) {
    struct stat st {};
    if (stat(path, &st) != 0) return false;

    out->clear();
    out->reserve(kSocketNameMaxLen);
    append_reverse_hex(static_cast<uint64_t>(st.st_ino), out);
    append_reverse_hex(static_cast<uint64_t>(st.st_dev), out);
    append_reverse_hex(static_cast<uint64_t>(st.st_mtim.tv_nsec), out);
    append_reverse_hex(static_cast<uint64_t>(st.st_mtim.tv_sec), out);
    append_reverse_hex(static_cast<uint64_t>(st.st_size), out);
    return !out->empty();
}

static bool read_string(int fd, std::string *out) {
    int32_t len = 0;
    if (!read_i32(fd, &len)) return false;
    if (len < 0) {
        out->clear();
        return true;
    }
    if (len > 1024 * 1024) return false;
    out->resize(static_cast<size_t>(len));
    return len == 0 || read_all(fd, out->data(), static_cast<size_t>(len));
}

static int recv_fd_record(int sock, int32_t *original_fd) {
    struct iovec iov = {
            .iov_base = original_fd,
            .iov_len = sizeof(*original_fd),
    };

    char control[CMSG_SPACE(sizeof(int))];
    memset(control, 0, sizeof(control));

    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof(control);

    ssize_t n = recvmsg(sock, &msg, MSG_WAITALL);
    if (n != sizeof(*original_fd) || (msg.msg_flags & MSG_CTRUNC) != 0) return -1;

    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    if (cmsg == nullptr ||
        cmsg->cmsg_level != SOL_SOCKET ||
        cmsg->cmsg_type != SCM_RIGHTS ||
        cmsg->cmsg_len != CMSG_LEN(sizeof(int))) {
        return -1;
    }

    int fd = -1;
    memcpy(&fd, CMSG_DATA(cmsg), sizeof(fd));
    return fd;
}

static bool parse_request(int client_fd, Request *req) {
    req->client_fd = client_fd;

    int32_t peer_self_field = 0;
    if (!read_i32(client_fd, &peer_self_field)) return false;

    int32_t group_count = 0;
    if (!read_i32(client_fd, &group_count)) return false;
    if (group_count < 0 || group_count > 1024) return false;
    req->groups.resize(static_cast<size_t>(group_count));
    for (int32_t i = 0; i < group_count; ++i) {
        int32_t gid = 0;
        if (!read_i32(client_fd, &gid)) return false;
        req->groups[static_cast<size_t>(i)] = static_cast<gid_t>(gid);
    }

    int32_t argc = 0;
    if (!read_i32(client_fd, &argc)) return false;
    if (argc <= 0 || argc > 4096) return false;
    req->argv.resize(static_cast<size_t>(argc));
    for (int32_t i = 0; i < argc; ++i) {
        if (!read_string(client_fd, &req->argv[static_cast<size_t>(i)])) return false;
    }

    int32_t envc = 0;
    if (!read_i32(client_fd, &envc)) return false;
    if (envc < 0 || envc > 8192) return false;
    req->envp.resize(static_cast<size_t>(envc));
    for (int32_t i = 0; i < envc; ++i) {
        if (!read_string(client_fd, &req->envp[static_cast<size_t>(i)])) return false;
    }

    int32_t fd_count = 0;
    if (!read_i32(client_fd, &fd_count)) return false;
    if (fd_count < 0 || fd_count > 32768) return false;
    req->fds.reserve(static_cast<size_t>(fd_count));
    for (int32_t i = 0; i < fd_count; ++i) {
        int32_t original = -1;
        int received = recv_fd_record(client_fd, &original);
        if (received < 0) return false;
        if (original < 0) {
            close(received);
            return false;
        }
        req->fds.push_back({original, received});
    }

    return true;
}

static bool fill_peer_info(int client_fd, Request *req) {
    struct ucred cred {};
    socklen_t len = sizeof(cred);
    if (getsockopt(client_fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) != 0) {
        return false;
    }
    req->peer_pid = cred.pid;
    req->peer_uid = cred.uid;
    req->peer_gid = cred.gid;
    return true;
}

static bool resolve_peer_cwd(Request *req) {
    char proc_path[64];
    snprintf(proc_path, sizeof(proc_path), "/proc/%d/cwd", req->peer_pid);

    char target[PATH_MAX + 1];
    ssize_t n = readlink(proc_path, target, PATH_MAX);
    if (n <= 0) return false;
    target[n] = '\0';
    req->peer_cwd.assign(target, static_cast<size_t>(n));
    return true;
}

static std::string basename_of(const std::string &path) {
    size_t p = path.rfind('/');
    return p == std::string::npos ? path : path.substr(p + 1);
}

static bool read_elf_class_abi(const char *path, AbiKind *out) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    unsigned char ident[5] = {};
    bool ok = read_all(fd, ident, sizeof(ident));
    close(fd);
    if (!ok || ident[0] != 0x7f || ident[1] != 'E' || ident[2] != 'L' || ident[3] != 'F') {
        return false;
    }
    if (ident[4] == 1) {
        *out = AbiKind::k32;
        return true;
    }
    if (ident[4] == 2) {
        *out = AbiKind::k64;
        return true;
    }
    return false;
}

static bool select_stock_path(Request *req) {
    if (req->argv.empty()) return false;
    const std::string &requested_path = req->argv[0];
    std::string base = basename_of(requested_path);

    if (base == "dex2oat32") {
        req->stock_path = "/apex/com.android.art/bin/dex2oat32";
        req->preload_fd = g_preload32_fd;
        req->abi = AbiKind::k32;
        return true;
    }
    if (base == "dex2oat64") {
        req->stock_path = "/apex/com.android.art/bin/dex2oat64";
        req->preload_fd = g_preload64_fd;
        req->abi = AbiKind::k64;
        return true;
    }
    if (base == "dex2oatd32") {
        req->stock_path = "/apex/com.android.art/bin/dex2oatd32";
        req->preload_fd = g_preload32_fd;
        req->abi = AbiKind::k32;
        return true;
    }
    if (base == "dex2oatd64") {
        req->stock_path = "/apex/com.android.art/bin/dex2oatd64";
        req->preload_fd = g_preload64_fd;
        req->abi = AbiKind::k64;
        return true;
    }

    if (base == "dex2oat" || base == "dex2oatd") {
        req->stock_path = std::string("/apex/com.android.runtime/bin/") + base;
        req->abi = base == "dex2oat" ? g_runtime_dex2oat_abi : g_runtime_dex2oatd_abi;
        req->preload_fd = req->abi == AbiKind::k32 ? g_preload32_fd : g_preload64_fd;
        return true;
    }

    LOGW("unsupported dex2oat %s", base.c_str());
    return false;
}

static std::string value_after(const std::string &arg, const char *prefix) {
    size_t n = strlen(prefix);
    if (arg.compare(0, n, prefix) == 0) return arg.substr(n);
    return {};
}

static bool parse_decimal_fd(const std::string &s, int *out) {
    if (s.empty()) return false;
    char *end = nullptr;
    errno = 0;
    long value = strtol(s.c_str(), &end, 10);
    if (errno != 0 || end == s.c_str() || *end != '\0' || value < 0 || value > INT_MAX) {
        return false;
    }
    *out = static_cast<int>(value);
    return true;
}

static int received_fd_for_original(const Request &req, int original_fd) {
    for (const FdRecord &rec: req.fds) {
        if (rec.original_fd == original_fd) return rec.received_fd;
    }
    return -1;
}

static std::string readlink_fd_path(int fd) {
    if (fd < 0) return {};

    char proc_path[64];
    snprintf(proc_path, sizeof(proc_path), "/proc/self/fd/%d", fd);

    char target[PATH_MAX + 1];
    ssize_t n = readlink(proc_path, target, PATH_MAX);
    if (n <= 0) return {};
    target[n] = '\0';

    const char deleted_suffix[] = " (deleted)";
    size_t len = static_cast<size_t>(n);
    size_t suffix_len = sizeof(deleted_suffix) - 1;
    if (len > suffix_len && memcmp(target + len - suffix_len, deleted_suffix, suffix_len) == 0) {
        target[len - suffix_len] = '\0';
    }
    return target;
}

static void parse_dex2oat_identity(Request *req) {
    for (const std::string &arg: req->argv) {
        std::string v;
        if (!(v = value_after(arg, "--zip-location=")).empty()) {
            req->apk_path = v;
        } else if (!(v = value_after(arg, "--oat-location=")).empty()) {
            req->odex_path = v;
            req->real_odex_path = v;
        }
    }

    int zip_fd = -1;
    int oat_fd = -1;
    for (const std::string &arg: req->argv) {
        std::string v;
        if (!(v = value_after(arg, "--zip-fd=")).empty()) {
            (void) parse_decimal_fd(v, &zip_fd);
        } else if (!(v = value_after(arg, "--oat-fd=")).empty()) {
            (void) parse_decimal_fd(v, &oat_fd);
        }
    }

    if (req->apk_path.empty() && zip_fd >= 0) {
        req->apk_path = readlink_fd_path(received_fd_for_original(*req, zip_fd));
    }

    if (oat_fd >= 0) {
        std::string real = readlink_fd_path(received_fd_for_original(*req, oat_fd));
        if (!real.empty()) {
            req->real_odex_path = real;
            if (req->odex_path.empty()) req->odex_path = real;
        }
    }
    if (req->real_odex_path.empty()) {
        req->real_odex_path = req->odex_path;
    }
}

static JNIEnv *attach_current_thread() {
    JNIEnv *env = nullptr;
    if (g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_OK) {
        return env;
    }
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
        return nullptr;
    }
    return env;
}

static bool call_is_noinline_needed(const std::string &apk_path) {
    JNIEnv *env = attach_current_thread();
    if (env == nullptr || g_dex2oat_service_class == nullptr || g_is_noinline_needed == nullptr) {
        return true;
    }
    jstring apk = env->NewStringUTF(apk_path.c_str());
    jboolean result = env->CallStaticBooleanMethod(g_dex2oat_service_class, g_is_noinline_needed, apk);
    env->DeleteLocalRef(apk);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return true;
    }
    return result == JNI_TRUE;
}

static void call_record_dex2oat(const Request &req) {
    if (req.apk_path.empty() || req.odex_path.empty() || req.real_odex_path.empty()) return;
    JNIEnv *env = attach_current_thread();
    if (env == nullptr || g_dex2oat_service_class == nullptr || g_record_dex2oat == nullptr) return;

    jstring apk = env->NewStringUTF(req.apk_path.c_str());
    jstring odex = env->NewStringUTF(req.odex_path.c_str());
    jstring real = env->NewStringUTF(req.real_odex_path.c_str());
    env->CallStaticVoidMethod(g_dex2oat_service_class, g_record_dex2oat, apk, odex, real);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(apk);
    env->DeleteLocalRef(odex);
    env->DeleteLocalRef(real);
}

static std::vector<char *> build_c_array(std::vector<std::string> &items) {
    std::vector<char *> out;
    out.reserve(items.size() + 1);
    for (std::string &s: items) out.push_back(const_cast<char *>(s.c_str()));
    out.push_back(nullptr);
    return out;
}

static void replace_ld_preload(Request *req, const char *value) {
    const char prefix[] = "LD_PRELOAD=";
    for (std::string &env: req->envp) {
        if (env.compare(0, sizeof(prefix) - 1, prefix) == 0) {
            env = value;
            return;
        }
    }
    req->envp.emplace_back(value);
}

static int max_fd_limit() {
    struct rlimit lim {};
    if (getrlimit(RLIMIT_NOFILE, &lim) != 0 || lim.rlim_cur == RLIM_INFINITY) {
        return 32768;
    }
    return static_cast<int>(lim.rlim_cur);
}

static bool fd_is_target(const Request &req, int fd) {
    for (const FdRecord &rec: req.fds) {
        if (rec.original_fd == fd) return true;
    }
    return false;
}

static int move_fd_out_of_targets(int fd, const Request &req, int safe_base) {
    if (fd < 0 || !fd_is_target(req, fd)) return fd;
    int moved = fcntl(fd, F_DUPFD_CLOEXEC, safe_base);
    if (moved < 0) return -1;
    close(fd);
    return moved;
}

static int dup_fd_out_of_targets(int fd, const Request &req, int safe_base) {
    if (fd < 0 || !fd_is_target(req, fd)) return fd;
    return fcntl(fd, F_DUPFD_CLOEXEC, safe_base);
}

static bool prepare_child_fds(Request *req) {
    int max_seen = 2;
    for (const FdRecord &rec: req->fds) {
        if (rec.original_fd < 0) return false;
        max_seen = std::max(max_seen, rec.original_fd);
        max_seen = std::max(max_seen, rec.received_fd);
    }
    if (req->should_noinline) max_seen = std::max(max_seen, req->preload_fd);
    max_seen = std::max(max_seen, req->client_fd);
    max_seen = std::max(max_seen, g_listen_fd);

    int limit = max_fd_limit();
    int safe_base = max_seen + 1;
    if (safe_base >= limit) return false;

    for (FdRecord &rec: req->fds) {
        if (rec.received_fd != rec.original_fd) {
            rec.received_fd = move_fd_out_of_targets(rec.received_fd, *req, safe_base);
            if (rec.received_fd < 0) return false;
        }
    }
    if (req->should_noinline) {
        int preload_fd = dup_fd_out_of_targets(req->preload_fd, *req, safe_base);
        req->owned_preload_fd = preload_fd != req->preload_fd;
        req->preload_fd = preload_fd;
        if (req->preload_fd < 0) return false;
    }
    return true;
}

static void close_request_fds(Request *req) {
    for (const FdRecord &rec: req->fds) {
        if (rec.received_fd >= 0) close(rec.received_fd);
    }
    if (req->owned_preload_fd && req->preload_fd >= 0) {
        close(req->preload_fd);
    }
}

static bool child_keep_fd(const Request &req, int fd) {
    for (const FdRecord &rec: req.fds) {
        if (rec.original_fd == fd) return true;
    }
    return req.should_noinline && req.preload_fd == fd;
}

static void close_non_keep_fds(const Request &req) {
    int limit = max_fd_limit();
    for (int fd = 3; fd < limit; ++fd) {
        if (!child_keep_fd(req, fd)) close(fd);
    }
}

static bool fill_wrapper_identity(Request *req) {
    struct stat st {};
    if (stat(kWrapperPath, &st) != 0) return false;
    req->wrapper_dev = st.st_dev;
    req->wrapper_ino = st.st_ino;
    return true;
}

static bool stock_path_is_wrapper(const Request &req, bool *is_wrapper) {
    struct stat st {};
    if (stat(req.stock_path.c_str(), &st) != 0) return false;
    *is_wrapper = st.st_dev == req.wrapper_dev && st.st_ino == req.wrapper_ino;
    return true;
}

static bool detach_stock_mount(const Request &req) {
    for (int i = 0; i < 8; ++i) {
        bool is_wrapper = false;
        if (!stock_path_is_wrapper(req, &is_wrapper)) return false;
        if (!is_wrapper) return true;
        if (umount2(req.stock_path.c_str(), MNT_DETACH) != 0) return false;
    }
    bool is_wrapper = true;
    return stock_path_is_wrapper(req, &is_wrapper) && !is_wrapper;
}

static void child_exec(Request *req, char **argv, char **envp) {
    char ns_path[64];
    snprintf(ns_path, sizeof(ns_path), "/proc/%d/ns/mnt", req->peer_pid);
    int ns_fd = open(ns_path, O_RDONLY | O_CLOEXEC);
    if (ns_fd < 0) _exit(1);

    if (setns(ns_fd, CLONE_NEWNS) != 0) _exit(1);
    close(ns_fd);

    if (unshare(CLONE_NEWNS) != 0) _exit(1);
    if (mount(nullptr, "/", nullptr, MS_REC | MS_PRIVATE, nullptr) != 0) _exit(1);
    if (!detach_stock_mount(*req)) _exit(1);
    if (chdir(req->peer_cwd.c_str()) != 0) _exit(1);

    for (const FdRecord &rec: req->fds) {
        if (rec.original_fd >= 0 && rec.received_fd >= 0 && rec.original_fd != rec.received_fd) {
            if (dup3(rec.received_fd, rec.original_fd, 0) < 0) _exit(1);
            close(rec.received_fd);
        }
    }

    if (req->should_noinline) {
        if (req->preload_fd < 0) _exit(1);
        int flags = fcntl(req->preload_fd, F_GETFD);
        if (flags >= 0) fcntl(req->preload_fd, F_SETFD, flags & ~FD_CLOEXEC);
    }

    if (setgroups(req->groups.size(), req->groups.empty() ? nullptr : req->groups.data()) != 0) {
        _exit(1);
    }
    if (setgid(req->peer_gid) != 0) _exit(1);
    if (setuid(req->peer_uid) != 0) _exit(1);

    int attr = open("/proc/self/attr/exec", O_WRONLY | O_CLOEXEC);
    if (attr < 0) _exit(1);
    if (write(attr, kDex2OatContext, strlen(kDex2OatContext)) < 0) _exit(1);
    close(attr);

    close_non_keep_fds(*req);
    execve(req->stock_path.c_str(), argv, envp);
    _exit(127);
}

static int map_wait_status_to_exit(int status) {
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 1;
}

static int handle_client(int client_fd) {
    Request req;
    if (!fill_peer_info(client_fd, &req)) return 1;
    if (!resolve_peer_cwd(&req)) return 1;
    if (!parse_request(client_fd, &req)) {
        close_request_fds(&req);
        return 1;
    }
    if (!select_stock_path(&req)) {
        close_request_fds(&req);
        return 1;
    }
    if (!fill_wrapper_identity(&req)) {
        close_request_fds(&req);
        return 1;
    }
    parse_dex2oat_identity(&req);

    req.should_noinline = req.apk_path.empty() || call_is_noinline_needed(req.apk_path);
    if (req.should_noinline) {
        if (req.preload_fd < 0) {
            close_request_fds(&req);
            return 1;
        }
    }

    if (!prepare_child_fds(&req)) {
        close_request_fds(&req);
        return 1;
    }
    if (req.should_noinline) {
        char preload_env[64];
        snprintf(preload_env, sizeof(preload_env), "LD_PRELOAD=/proc/self/fd/%d", req.preload_fd);
        replace_ld_preload(&req, preload_env);
    }
    std::vector<char *> argv = build_c_array(req.argv);
    std::vector<char *> envp = build_c_array(req.envp);

    pid_t pid = fork();
    if (pid < 0) {
        close_request_fds(&req);
        return 1;
    }
    if (pid == 0) child_exec(&req, argv.data(), envp.data());

    int status = 0;
    for (;;) {
        if (waitpid(pid, &status, 0) >= 0) break;
        if (errno == EINTR) continue;
        close_request_fds(&req);
        return 1;
    }

    int exit_code = map_wait_status_to_exit(status);
    if (exit_code == 0) call_record_dex2oat(req);
    close_request_fds(&req);
    return exit_code;
}

static void *accept_loop(void *) {
    for (;;) {
        int client = accept4(g_listen_fd, nullptr, nullptr, SOCK_CLOEXEC);
        if (client < 0) continue;
        int exit_code = handle_client(client);
        send_i32_no_signal(client, exit_code);
        close(client);
    }
    return nullptr;
}

static bool write_file_string(const char *path, const char *value) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return false;
    bool ok = write_all(fd, value, strlen(value));
    close(fd);
    return ok;
}

static bool clear_file_string(const char *path) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char empty = '\0';
    bool ok;
    do {
        ok = write(fd, &empty, 0) == 0;
    } while (!ok && errno == EINTR);
    close(fd);
    return ok;
}

static bool set_sockcreate_context(const char *context) {
    if (write_file_string("/proc/thread-self/attr/sockcreate", context)) {
        return true;
    }

    char path[64];
    long tid = syscall(__NR_gettid);
    if (tid <= 0) return false;
    snprintf(path, sizeof(path), "/proc/%ld/attr/sockcreate", tid);
    return write_file_string(path, context);
}

static void clear_sockcreate_context() {
    if (clear_file_string("/proc/thread-self/attr/sockcreate")) {
        return;
    }

    char path[64];
    long tid = syscall(__NR_gettid);
    if (tid <= 0) return;
    snprintf(path, sizeof(path), "/proc/%ld/attr/sockcreate", tid);
    (void) clear_file_string(path);
}

static bool bind_dex2oat_socket() {
    (void) set_sockcreate_context(kDex2OatContext);

    g_listen_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (g_listen_fd < 0) {
        clear_sockcreate_context();
        return false;
    }

    struct sockaddr_un addr {};
    addr.sun_family = AF_UNIX;
    std::string socket_name;
    if (!build_socket_name(kWrapperPath, &socket_name)) {
        clear_sockcreate_context();
        close(g_listen_fd);
        g_listen_fd = -1;
        return false;
    }
    memcpy(addr.sun_path + 1, socket_name.data(), socket_name.size());
    size_t len = offsetof(struct sockaddr_un, sun_path) + 1 + socket_name.size();
    if (bind(g_listen_fd, reinterpret_cast<struct sockaddr *>(&addr), len) != 0) {
        clear_sockcreate_context();
        close(g_listen_fd);
        g_listen_fd = -1;
        return false;
    }
    clear_sockcreate_context();
    if (listen(g_listen_fd, 128) != 0) {
        close(g_listen_fd);
        g_listen_fd = -1;
        return false;
    }
    return true;
}

static bool mount_one_wrapper(const char *target) {
    if (access(target, F_OK) != 0) return true;
    if (mount(kWrapperPath, target, nullptr, MS_BIND, nullptr) != 0) return false;
    if (mount(nullptr, target, nullptr, MS_BIND | MS_REMOUNT | MS_RDONLY, nullptr) != 0) return false;
    return true;
}

static bool mount_wrapper_in_current_ns() {
    bool ok = true;
    ok &= mount_one_wrapper("/apex/com.android.art/bin/dex2oat32");
    ok &= mount_one_wrapper("/apex/com.android.art/bin/dex2oatd32");
    ok &= mount_one_wrapper("/apex/com.android.art/bin/dex2oat64");
    ok &= mount_one_wrapper("/apex/com.android.art/bin/dex2oatd64");
    ok &= mount_one_wrapper("/apex/com.android.runtime/bin/dex2oat");
    ok &= mount_one_wrapper("/apex/com.android.runtime/bin/dex2oatd");
    if (!ok) {
        (void) umount2("/apex/com.android.art/bin/dex2oat32", MNT_DETACH);
        (void) umount2("/apex/com.android.art/bin/dex2oatd32", MNT_DETACH);
        (void) umount2("/apex/com.android.art/bin/dex2oat64", MNT_DETACH);
        (void) umount2("/apex/com.android.art/bin/dex2oatd64", MNT_DETACH);
        (void) umount2("/apex/com.android.runtime/bin/dex2oat", MNT_DETACH);
        (void) umount2("/apex/com.android.runtime/bin/dex2oatd", MNT_DETACH);
    }
    return ok;
}

static bool unmount_wrapper_in_current_ns() {
    (void) umount2("/apex/com.android.art/bin/dex2oat32", MNT_DETACH);
    (void) umount2("/apex/com.android.art/bin/dex2oatd32", MNT_DETACH);
    (void) umount2("/apex/com.android.art/bin/dex2oat64", MNT_DETACH);
    (void) umount2("/apex/com.android.art/bin/dex2oatd64", MNT_DETACH);
    (void) umount2("/apex/com.android.runtime/bin/dex2oat", MNT_DETACH);
    (void) umount2("/apex/com.android.runtime/bin/dex2oatd", MNT_DETACH);
    return true;
}

static bool run_in_init_mount_ns(bool (*fn)()) {
    pid_t pid = fork();
    if (pid < 0) return false;
    if (pid == 0) {
        int ns = open("/proc/1/ns/mnt", O_RDONLY | O_CLOEXEC);
        if (ns < 0) _exit(1);
        if (setns(ns, CLONE_NEWNS) != 0) _exit(1);
        close(ns);
        _exit(fn() ? 0 : 1);
    }

    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return false;
    }
    return WIFEXITED(status) && WEXITSTATUS(status) == 0;
}

static bool mount_wrapper() {
    return run_in_init_mount_ns(mount_wrapper_in_current_ns);
}

static void unmount_wrapper() {
    (void) run_in_init_mount_ns(unmount_wrapper_in_current_ns);
}

static int create_preload_memfd(const char *path) {
    const char *name = strrchr(path, '/');
    name = name == nullptr ? path : name + 1;

    int memfd = static_cast<int>(syscall(__NR_memfd_create, name, MFD_CLOEXEC));
    if (memfd < 0) return -1;

    int source = open(path, O_RDONLY | O_CLOEXEC);
    if (source < 0) {
        close(memfd);
        return -1;
    }

    struct stat st {};
    if (fstat(source, &st) != 0 || st.st_size < 0) {
        close(source);
        close(memfd);
        return -1;
    }

    off_t off = 0;
    off_t remaining = st.st_size;
    while (remaining > 0) {
        ssize_t n = sendfile(memfd, source, &off, static_cast<size_t>(remaining));
        if (n < 0) {
            if (errno == EINTR) continue;
            close(source);
            close(memfd);
            return -1;
        }
        if (n == 0) break;
        remaining -= n;
    }
    close(source);
    if (remaining != 0) {
        close(memfd);
        return -1;
    }

    (void) fsetxattr(memfd, "security.selinux", kSystemFileContext,
                     strlen(kSystemFileContext) + 1, 0);
    lseek(memfd, 0, SEEK_SET);

    char proc_fd[64];
    snprintf(proc_fd, sizeof(proc_fd), "/proc/self/fd/%d", memfd);
    int readonly = open(proc_fd, O_RDONLY | O_CLOEXEC);
    close(memfd);
    if (readonly < 0) return -1;
    lseek(readonly, 0, SEEK_SET);
    return readonly;
}

}  // namespace

extern "C" jint Dex2Oat_nativeStart_impl(JNIEnv *env, jclass clazz) {
    if (env->GetJavaVM(&g_vm) != JNI_OK) return 2;

    g_dex2oat_service_class = reinterpret_cast<jclass>(env->NewGlobalRef(clazz));
    if (g_dex2oat_service_class == nullptr) return 2;

    g_is_noinline_needed = env->GetStaticMethodID(clazz, "isNoInlineNeeded", "(Ljava/lang/String;)Z");
    g_record_dex2oat = env->GetStaticMethodID(clazz, "recordDex2oat",
                                              "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    if (g_is_noinline_needed == nullptr || g_record_dex2oat == nullptr) return 2;

    if (access(kWrapperPath, R_OK) != 0) return 2;
    (void) read_elf_class_abi("/apex/com.android.runtime/bin/dex2oat", &g_runtime_dex2oat_abi);
    (void) read_elf_class_abi("/apex/com.android.runtime/bin/dex2oatd", &g_runtime_dex2oatd_abi);

    g_preload64_fd = access(kPreload64, R_OK) == 0 ? create_preload_memfd(kPreload64) : -1;
    g_preload32_fd = access(kPreload32, R_OK) == 0 ? create_preload_memfd(kPreload32) : -1;
    if (g_preload64_fd < 0 && g_preload32_fd < 0) return 2;

    if (!bind_dex2oat_socket()) return 2;

    pthread_t thread;
    if (pthread_create(&thread, nullptr, accept_loop, nullptr) != 0) return 2;
    pthread_detach(thread);

    if (!mount_wrapper()) return 1;
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_lsposed_lspd_service_Dex2OatService_nativeStart(JNIEnv *env, jclass clazz) {
    return Dex2Oat_nativeStart_impl(env, clazz);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_lsposed_lspd_service_Dex2OatService_mountWrapper(JNIEnv *, jclass) {
    return mount_wrapper() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_lsposed_lspd_service_Dex2OatService_unmountWrapper(JNIEnv *, jclass) {
    unmount_wrapper();
}
