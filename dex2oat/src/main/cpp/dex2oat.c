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
 * Copyright (C) 2022 LSPosed Contributors
 */

//
// Created by Nullptr on 2022/4/1.
//

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

extern char **environ;

static const char kDex2OatSockContext[] = "u:r:dex2oat:s0";

enum {
    kSocketNameMaxLen = 40,
};

static void append_reverse_hex(uint64_t value, char *out, size_t *len) {
    static const char kHex[] = "0123456789abcdef";
    while (value != 0 && *len < kSocketNameMaxLen) {
        out[(*len)++] = kHex[value & 0xfu];
        value >>= 4;
    }
}

static int build_socket_name(const char *path, char out[kSocketNameMaxLen + 1], size_t *out_len) {
    struct stat st;
    if (stat(path, &st) != 0) return -1;

    size_t len = 0;
    append_reverse_hex((uint64_t) st.st_ino, out, &len);
    append_reverse_hex((uint64_t) st.st_dev, out, &len);
    append_reverse_hex((uint64_t) st.st_mtim.tv_nsec, out, &len);
    append_reverse_hex((uint64_t) st.st_mtim.tv_sec, out, &len);
    append_reverse_hex((uint64_t) st.st_size, out, &len);
    if (len == 0) return -1;
    out[len] = '\0';
    *out_len = len;
    return 0;
}

struct FdRecord {
    int original_fd;
    int temp_fd;
};

static int write_all(int fd, const void *buf, size_t len) {
    const char *p = (const char *) buf;
    while (len != 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        p += n;
        len -= (size_t) n;
    }
    return 0;
}

static int read_all(int fd, void *buf, size_t len) {
    char *p = (char *) buf;
    while (len != 0) {
        ssize_t n = read(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        p += n;
        len -= (size_t) n;
    }
    return 0;
}

static int write_i32(int fd, int32_t value) {
    return write_all(fd, &value, sizeof(value));
}

static int read_i32(int fd, int32_t *value) {
    return read_all(fd, value, sizeof(*value));
}

static int write_string(int fd, const char *s) {
    int32_t len = s != NULL ? (int32_t) strlen(s) : -1;
    if (write_i32(fd, len) < 0) return -1;
    if (len <= 0) return 0;
    return write_all(fd, s, (size_t) len);
}

static int write_file_string(const char *path, const char *value) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    int rc = write_all(fd, value, strlen(value));
    close(fd);
    return rc;
}

static int current_context_is(const char *context) {
    char current[128];
    int fd = open("/proc/thread-self/attr/current", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;

    ssize_t n;
    do {
        n = read(fd, current, sizeof(current) - 1);
    } while (n < 0 && errno == EINTR);
    close(fd);
    if (n <= 0) return 0;

    current[n] = '\0';
    for (ssize_t i = 0; i < n; ++i) {
        if (current[i] == '\0' || current[i] == '\n' || current[i] == '\r' ||
            current[i] == ' ' || current[i] == '\t') {
            current[i] = '\0';
            break;
        }
    }
    return strcmp(current, context) == 0;
}

static int clear_file_string(const char *path) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return -1;

    char empty = '\0';
    int rc;
    do {
        rc = write(fd, &empty, 0) == 0 ? 0 : -1;
    } while (rc < 0 && errno == EINTR);
    close(fd);
    return rc;
}

static int set_sockcreate_context(const char *context) {
    if (write_file_string("/proc/thread-self/attr/sockcreate", context) == 0) {
        return 0;
    }

    char path[64];
    long tid = syscall(__NR_gettid);
    if (tid <= 0) return -1;
    snprintf(path, sizeof(path), "/proc/%ld/attr/sockcreate", tid);
    return write_file_string(path, context);
}

static void clear_sockcreate_context(void) {
    if (clear_file_string("/proc/thread-self/attr/sockcreate") == 0) {
        return;
    }

    char path[64];
    long tid = syscall(__NR_gettid);
    if (tid <= 0) return;
    snprintf(path, sizeof(path), "/proc/%ld/attr/sockcreate", tid);
    (void) clear_file_string(path);
}

static int connect_daemon_socket(void) {
    int clear_context = 0;
    if (!current_context_is(kDex2OatSockContext)) {
        clear_context = set_sockcreate_context(kDex2OatSockContext) == 0;
    }

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        if (clear_context) clear_sockcreate_context();
        return -1;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    char socket_name[kSocketNameMaxLen + 1];
    size_t socket_name_len = 0;
    if (build_socket_name("/proc/self/exe", socket_name, &socket_name_len) != 0) {
        close(fd);
        if (clear_context) clear_sockcreate_context();
        return -1;
    }
    memcpy(addr.sun_path + 1, socket_name, socket_name_len);

    size_t len = offsetof(struct sockaddr_un, sun_path) + 1 + socket_name_len;
    if (connect(fd, (struct sockaddr *) &addr, (socklen_t) len) < 0) {
        close(fd);
        if (clear_context) clear_sockcreate_context();
        return -1;
    }
    if (clear_context) clear_sockcreate_context();
    return fd;
}

static int send_one_fd(int sock, int original_fd, int actual_fd) {
    int32_t original = original_fd;
    struct iovec iov = {
            .iov_base = &original,
            .iov_len = sizeof(original),
    };

    char control[CMSG_SPACE(sizeof(int))];
    memset(control, 0, sizeof(control));

    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof(control);

    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cmsg), &actual_fd, sizeof(actual_fd));

    return sendmsg(sock, &msg, 0) < 0 ? -1 : 0;
}

static int is_decimal_name(const char *name) {
    if (name == NULL || *name == '\0') return 0;
    for (const char *p = name; *p; ++p) {
        if (*p < '0' || *p > '9') return 0;
    }
    return 1;
}

static int scan_open_fds(int exclude_fd, struct FdRecord **out_records, int *out_count) {
    DIR *dir = opendir("/proc/self/fd");
    if (dir == NULL) return -1;

    int dir_fd = dirfd(dir);
    int capacity = 64;
    int count = 0;
    int *originals = (int *) calloc((size_t) capacity, sizeof(*originals));
    if (originals == NULL) {
        closedir(dir);
        return -1;
    }

    for (;;) {
        errno = 0;
        struct dirent *ent = readdir(dir);
        if (ent == NULL) break;
        if (!is_decimal_name(ent->d_name)) continue;

        int original = (int) strtol(ent->d_name, NULL, 10);
        if (original == dir_fd) continue;
        if (original == exclude_fd) continue;

        if (count == capacity) {
            int next_capacity = capacity * 2;
            int *next = (int *) realloc(originals, (size_t) next_capacity * sizeof(*originals));
            if (next == NULL) {
                free(originals);
                closedir(dir);
                return -1;
            }
            originals = next;
            capacity = next_capacity;
        }

        originals[count++] = original;
    }
    closedir(dir);

    if (count == 0) {
        free(originals);
        *out_records = NULL;
        *out_count = 0;
        return 0;
    }

    struct FdRecord *records = (struct FdRecord *) calloc((size_t) count, sizeof(*records));
    if (records == NULL) {
        free(originals);
        return -1;
    }

    int out = 0;
    for (int i = 0; i < count; ++i) {
        int dupfd = fcntl(originals[i], F_DUPFD_CLOEXEC, 0);
        if (dupfd < 0) {
            for (int j = 0; j < out; ++j) close(records[j].temp_fd);
            free(records);
            free(originals);
            return -1;
        }
        records[out].original_fd = originals[i];
        records[out].temp_fd = dupfd;
        ++out;
    }

    free(originals);
    *out_records = records;
    *out_count = out;
    return 0;
}

static int send_fd_table(int sock) {
    struct FdRecord *records = NULL;
    int count = 0;
    if (scan_open_fds(sock, &records, &count) < 0) return -1;

    int rc = write_i32(sock, count);
    for (int i = 0; rc == 0 && i < count; ++i) {
        rc = send_one_fd(sock, records[i].original_fd, records[i].temp_fd);
    }

    for (int i = 0; i < count; ++i) close(records[i].temp_fd);
    free(records);
    return rc;
}

static int count_env(char **envp) {
    int n = 0;
    if (envp != NULL) {
        while (envp[n] != NULL) ++n;
    }
    return n;
}

static int send_request(int sock, int argc, char **argv, char **envp) {
    if (write_i32(sock, (int32_t) getpid()) < 0) return -1;

    int group_count = getgroups(0, NULL);
    gid_t *groups = NULL;
    if (group_count > 0) {
        groups = (gid_t *) calloc((size_t) group_count, sizeof(*groups));
        if (groups == NULL || getgroups(group_count, groups) < 0) {
            free(groups);
            return -1;
        }
    } else if (group_count < 0) {
        group_count = 0;
    }

    if (write_i32(sock, group_count) < 0) {
        free(groups);
        return -1;
    }
    for (int i = 0; i < group_count; ++i) {
        if (write_i32(sock, (int32_t) groups[i]) < 0) {
            free(groups);
            return -1;
        }
    }
    free(groups);

    if (write_i32(sock, argc) < 0) return -1;
    for (int i = 0; i < argc; ++i) {
        if (write_string(sock, argv[i]) < 0) return -1;
    }

    int envc = count_env(envp);
    if (write_i32(sock, envc) < 0) return -1;
    for (int i = 0; i < envc; ++i) {
        if (write_string(sock, envp[i]) < 0) return -1;
    }

    return send_fd_table(sock);
}

int main(int argc, char **argv) {
    int sock = connect_daemon_socket();
    if (sock < 0) _exit(1);

    if (send_request(sock, argc, argv, environ) < 0) {
        close(sock);
        _exit(1);
    }

    int32_t exit_code = 1;
    if (read_i32(sock, &exit_code) < 0) {
        close(sock);
        _exit(1);
    }

    close(sock);
    _exit(exit_code);
}
