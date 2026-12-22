#define _GNU_SOURCE

#include "fg_nsmap.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pwd.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define MAX_RANGES 64

typedef struct {
    unsigned long start;
    unsigned long count;
} subid_range;

static int parse_ul(const char *s, unsigned long *out) {
    if (s == NULL || *s == '\0') {
        return -1;
    }
    unsigned long value = 0;
    for (const char *p = s; *p != '\0'; p++) {
        if (*p < '0' || *p > '9') {
            return -1;
        }
        unsigned long digit = (unsigned long) (*p - '0');
        if (value > (ULONG_MAX - digit) / 10) {
            return -1;
        }
        value = value * 10 + digit;
    }
    if (value > (unsigned long) UINT32_MAX) {
        return -1;
    }
    *out = value;
    return 0;
}

static int collect_ranges(const char *path, unsigned long id, const char *name,
                          subid_range *out, int max) {
    FILE *f = fopen(path, "r");
    if (f == NULL) {
        return -errno;
    }
    char idbuf[32];
    snprintf(idbuf, sizeof(idbuf), "%lu", id);
    char *line = NULL;
    size_t cap = 0;
    int count = 0;
    int result = 0;
    while (getline(&line, &cap, f) >= 0) {
        char *nl = strchr(line, '\n');
        if (nl != NULL) {
            *nl = '\0';
        }
        if (line[0] == '\0' || line[0] == '#') {
            continue;
        }
        char *f0 = line;
        char *f1 = strchr(f0, ':');
        if (f1 == NULL) {
            continue;
        }
        *f1++ = '\0';
        char *f2 = strchr(f1, ':');
        if (f2 == NULL) {
            continue;
        }
        *f2++ = '\0';
        if (strcmp(f0, idbuf) != 0 && (name == NULL || strcmp(f0, name) != 0)) {
            continue;
        }
        unsigned long start, range_count;
        if (parse_ul(f1, &start) != 0 || parse_ul(f2, &range_count) != 0
            || range_count == 0 || range_count - 1 > (unsigned long) UINT32_MAX - start) {
            continue;
        }
        if (count < max) {
            out[count].start = start;
            out[count].count = range_count;
            count++;
        }
    }
    if (ferror(f)) {
        result = errno != 0 ? -errno : -EIO;
    }
    free(line);
    if (fclose(f) != 0 && result == 0) {
        result = -errno;
    }
    return result != 0 ? result : count;
}

static int build_map(const subid_range *r, int n, unsigned long self,
                     char *buf, size_t buflen) {
    int off = snprintf(buf, buflen, "0 %lu 1\n", self);
    if (off < 0 || (size_t) off >= buflen) {
        return -1;
    }
    unsigned long inside = 1;
    for (int i = 0; i < n; i++) {
        int w = snprintf(buf + off, buflen - (size_t) off, "%lu %lu %lu\n",
                         inside, r[i].start, r[i].count);
        if (w < 0 || (size_t) (off + w) >= buflen) {
            return -1;
        }
        off += w;
        inside += r[i].count;
    }
    return 0;
}

static int build_maps(uid_t uid, gid_t gid, const char *name,
                      const char *subuid_path, const char *subgid_path,
                      char *umap, size_t umap_len, char *gmap, size_t gmap_len,
                      char *err, size_t err_len) {
    subid_range ur[MAX_RANGES], gr[MAX_RANGES];
    int un = collect_ranges(subuid_path, (unsigned long) uid, name, ur, MAX_RANGES);
    int gn = collect_ranges(subgid_path, (unsigned long) uid, name, gr, MAX_RANGES);
    if (un < 0 || gn < 0) {
        int err_no = un < 0 ? -un : -gn;
        const char *path = un < 0 ? subuid_path : subgid_path;
        if (err != NULL && err_len > 0) {
            snprintf(err, err_len, "reading %s: %s", path, strerror(err_no));
        }
        return FG_USERMAP_EXIT_SUBID_IO;
    }
    if (un == 0 || gn == 0) {
        if (err != NULL && err_len > 0) {
            snprintf(err, err_len, "no subuid/subgid range for %s",
                     name != NULL ? name : "this user");
        }
        return FG_USERMAP_EXIT_NO_RANGE;
    }
    if (build_map(ur, un, (unsigned long) uid, umap, umap_len) != 0
        || build_map(gr, gn, (unsigned long) gid, gmap, gmap_len) != 0) {
        if (err != NULL && err_len > 0) {
            snprintf(err, err_len, "mapping too large");
        }
        return FG_USERMAP_EXIT_MAP_TOO_LARGE;
    }
    return FG_USERMAP_EXIT_OK;
}

static int write_target_maps(const char *pid, const char *umap, const char *gmap) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%s/setgroups", pid);
    int rc = fg_write_file_all(path, "deny");
    if (rc != 0) {
        fprintf(stderr, "fg_usermap: writing %s: %s\n", path, strerror(-rc));
        return FG_USERMAP_EXIT_SETGROUPS;
    }
    snprintf(path, sizeof(path), "/proc/%s/uid_map", pid);
    rc = fg_write_file_all(path, umap);
    if (rc != 0) {
        fprintf(stderr, "fg_usermap: writing %s: %s\n", path, strerror(-rc));
        return FG_USERMAP_EXIT_UID_MAP;
    }
    snprintf(path, sizeof(path), "/proc/%s/gid_map", pid);
    rc = fg_write_file_all(path, gmap);
    if (rc != 0) {
        fprintf(stderr, "fg_usermap: writing %s: %s\n", path, strerror(-rc));
        return FG_USERMAP_EXIT_GID_MAP;
    }
    return FG_USERMAP_EXIT_OK;
}

static int target_uid(const char *pid, unsigned long *uid_out) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%s/status", pid);
    FILE *f = fopen(path, "r");
    if (f == NULL) {
        return -1;
    }
    char *line = NULL;
    size_t cap = 0;
    int ok = -1;
    while (getline(&line, &cap, f) >= 0) {
        if (strncmp(line, "Uid:", 4) == 0) {
            unsigned long real;
            if (sscanf(line + 4, "%lu", &real) == 1) {
                *uid_out = real;
                ok = 0;
            }
            break;
        }
    }
    free(line);
    fclose(f);
    return ok;
}

static int valid_pid(const char *pid) {
    if (pid == NULL || *pid == '\0') {
        return 0;
    }
    unsigned long value = 0;
    for (const char *p = pid; *p != '\0'; p++) {
        if (*p < '0' || *p > '9') {
            return 0;
        }
        if (value > ((unsigned long) INT_MAX - (unsigned long) (*p - '0')) / 10) {
            return 0;
        }
        value = value * 10 + (unsigned long) (*p - '0');
    }
    return value > 0;
}

int main(int argc, char **argv) {
    if (argc != 3) {
        fprintf(stderr, "usage: fg_usermap <target_pid> <ready_fd>\n");
        return FG_USERMAP_EXIT_USAGE;
    }
    const char *pid = argv[1];
    int ready_fd = atoi(argv[2]);
    if (!valid_pid(pid) || ready_fd < 0) {
        fprintf(stderr, "fg_usermap: invalid target pid or ready fd\n");
        return FG_USERMAP_EXIT_USAGE;
    }

    unsigned long target;
    if (target_uid(pid, &target) != 0) {
        fprintf(stderr, "fg_usermap: cannot read /proc/%s/status\n", pid);
        return FG_USERMAP_EXIT_TARGET;
    }
    if (target != (unsigned long) getuid()) {
        fprintf(stderr, "fg_usermap: target uid %lu is not the caller's uid %lu\n",
                target, (unsigned long) getuid());
        return FG_USERMAP_EXIT_TARGET;
    }

    char c;
    if (read(ready_fd, &c, 1) != 1) {
        fprintf(stderr, "fg_usermap: sync pipe closed\n");
        return FG_USERMAP_EXIT_SYNC;
    }

    uid_t uid = getuid();
    gid_t gid = getgid();
    struct passwd *pw = getpwuid(uid);
    const char *name = pw != NULL ? pw->pw_name : NULL;

    char umap[4096], gmap[4096], err[256];
    int rc = build_maps(uid, gid, name, "/etc/subuid", "/etc/subgid",
                        umap, sizeof(umap), gmap, sizeof(gmap), err, sizeof(err));
    if (rc != FG_USERMAP_EXIT_OK) {
        fprintf(stderr, "fg_usermap: %s\n", err);
        return rc;
    }
    return write_target_maps(pid, umap, gmap);
}
