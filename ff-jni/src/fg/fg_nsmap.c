#include "fg_nsmap.h"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

int fg_write_file_all(const char *path, const char *data) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) {
        return -errno;
    }
    size_t len = strlen(data);
    size_t off = 0;
    int rc = 0;
    while (off < len) {
        ssize_t written = write(fd, data + off, len - off);
        if (written < 0) {
            if (errno == EINTR) {
                continue;
            }
            rc = -errno;
            break;
        }
        if (written == 0) {
            rc = -EIO;
            break;
        }
        off += (size_t) written;
    }
    if (close(fd) != 0 && rc == 0) {
        rc = -errno;
    }
    return rc;
}

static int write_proc_file(const char *proc_dir, const char *name, const char *data,
                           const char **failed_file) {
    char path[4096];
    int len = snprintf(path, sizeof(path), "%s/%s", proc_dir, name);
    if (len < 0 || (size_t) len >= sizeof(path)) {
        if (failed_file != NULL) {
            *failed_file = name;
        }
        return -ENAMETOOLONG;
    }
    int rc = fg_write_file_all(path, data);
    if (rc != 0 && failed_file != NULL) {
        *failed_file = name;
    }
    return rc;
}

int fg_write_single_line_map_at(const char *proc_dir, uid_t uid, gid_t gid,
                                const char **failed_file) {
    char uid_map[64];
    char gid_map[64];
    if (failed_file != NULL) {
        *failed_file = NULL;
    }
    snprintf(uid_map, sizeof(uid_map), "0 %lu 1\n", (unsigned long) uid);
    snprintf(gid_map, sizeof(gid_map), "0 %lu 1\n", (unsigned long) gid);
    int rc = write_proc_file(proc_dir, "setgroups", "deny", failed_file);
    if (rc == 0) {
        rc = write_proc_file(proc_dir, "uid_map", uid_map, failed_file);
    }
    if (rc == 0) {
        rc = write_proc_file(proc_dir, "gid_map", gid_map, failed_file);
    }
    return rc;
}
