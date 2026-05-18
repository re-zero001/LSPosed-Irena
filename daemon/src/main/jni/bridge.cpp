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
 * Copyright (C) 2026 LSPosed Contributors
 */

#include "logging.h"

#include <jni.h>

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <sys/wait.h>
#include <unistd.h>

namespace {

bool wait_child(pid_t pid) {
    int status = 0;
    pid_t result;
    do {
        result = waitpid(pid, &status, 0);
    } while (result < 0 && errno == EINTR);
    if (result < 0) {
        PLOGE("waitpid bridge launcher");
        return false;
    }
    return WIFEXITED(status) && WEXITSTATUS(status) == 0;
}

bool read_ready_byte(int fd) {
    char ready = 0;
    ssize_t result;
    do {
        result = read(fd, &ready, sizeof(ready));
    } while (result < 0 && errno == EINTR);
    if (result < 0) {
        PLOGE("read bridge ready");
        return false;
    }
    if (result != sizeof(ready) || ready != 1) {
        LOGE("read bridge ready failed");
        return false;
    }
    return true;
}

void clear_cloexec(int fd) {
    int flags;
    do {
        flags = fcntl(fd, F_GETFD);
    } while (flags < 0 && errno == EINTR);
    if (flags < 0) {
        return;
    }
    do {
        flags = fcntl(fd, F_SETFD, flags & ~FD_CLOEXEC);
    } while (flags < 0 && errno == EINTR);
}

[[noreturn]] void exec_bridge(int ready_fd, pid_t daemon_pid) {
    clear_cloexec(ready_fd);

    char ready_fd_arg[16];
    char daemon_pid_arg[16];
    snprintf(ready_fd_arg, sizeof(ready_fd_arg), "%d", ready_fd);
    snprintf(daemon_pid_arg, sizeof(daemon_pid_arg), "%d", daemon_pid);

    execl("./lspd", "lspbridge", "--system-server-bridge", ready_fd_arg, daemon_pid_arg, nullptr);
    _exit(1);
}

}

extern "C" JNIEXPORT void JNICALL
Java_org_lsposed_lspd_service_LSPSystemServerService_nativeStartBridge(JNIEnv *, jclass) {
    int pipe_fd[2];
    if (pipe(pipe_fd) != 0) {
        PLOGE("create bridge pipe");
        return;
    }

    auto close_pipe = [&]() {
        close(pipe_fd[0]);
        close(pipe_fd[1]);
    };

    pid_t daemon_pid = getpid();
    pid_t launcher_pid = fork();
    if (launcher_pid < 0) {
        PLOGE("fork bridge launcher");
        close_pipe();
        return;
    }

    if (launcher_pid == 0) {
        close(pipe_fd[0]);
        pid_t bridge_pid = fork();
        if (bridge_pid < 0) {
            close(pipe_fd[1]);
            _exit(1);
        }
        if (bridge_pid > 0) {
            close(pipe_fd[1]);
            _exit(0);
        }
        exec_bridge(pipe_fd[1], daemon_pid);
    }

    close(pipe_fd[1]);
    if (wait_child(launcher_pid)) {
        read_ready_byte(pipe_fd[0]);
    }
    close(pipe_fd[0]);
}
