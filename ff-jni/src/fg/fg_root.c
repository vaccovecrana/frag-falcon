#define _GNU_SOURCE

#include "fg_root.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/openat2.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/stat.h>
#include <unistd.h>

#ifndef SYS_openat2
#define SYS_openat2 437
#endif

int fg_open_in_root(int root_fd, const char *rel, int flags, int mode) {
    struct open_how how;
    memset(&how, 0, sizeof(how));
    how.flags = (unsigned long long) flags;
    how.mode = (unsigned long long) mode;
    how.resolve = RESOLVE_IN_ROOT | RESOLVE_NO_MAGICLINKS;
    long r = syscall(SYS_openat2, root_fd, rel, &how, sizeof(how));
    if (r < 0) {
        return -errno;
    }
    return (int) r;
}

long fg_root_open(const char *path) {
    int fd = open(path, O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) {
        return -errno;
    }
    return fd;
}

void fg_split_parent(const char *rel, char *parent, size_t plen, char *leaf, size_t llen) {
    size_t n = strlen(rel);
    while (n > 0 && rel[n - 1] == '/') {
        n--;
    }
    size_t slash = (size_t) -1;
    for (size_t i = 0; i < n; i++) {
        if (rel[i] == '/') {
            slash = i;
        }
    }
    if (slash == (size_t) -1) {
        parent[0] = '\0';
        snprintf(leaf, llen, "%.*s", (int) n, rel);
    } else {
        snprintf(parent, plen, "%.*s", (int) slash, rel);
        snprintf(leaf, llen, "%.*s", (int) (n - slash - 1), rel + slash + 1);
    }
}

int fg_mkdir_in_root(int root_fd, const char *rel, int mode) {
    if (rel == NULL || rel[0] == '\0' || strcmp(rel, ".") == 0) {
        return 0;
    }
    int existing = fg_open_in_root(root_fd, rel, O_PATH | O_DIRECTORY | O_NOFOLLOW, 0);
    if (existing >= 0) {
        close(existing);
        return 0;
    }
    if (existing != -ENOENT) {
        return existing;
    }

    char parent[4096];
    char leaf[512];
    fg_split_parent(rel, parent, sizeof(parent), leaf, sizeof(leaf));

    int rc = fg_mkdir_in_root(root_fd, parent, mode);
    if (rc != 0) {
        return rc;
    }
    int parent_fd = fg_open_in_root(root_fd, parent[0] ? parent : ".", O_PATH | O_DIRECTORY, 0);
    if (parent_fd < 0) {
        return parent_fd;
    }
    int mk = mkdirat(parent_fd, leaf, mode);
    int saved = errno;
    if (mk == 0) {
        return close(parent_fd) == 0 ? 0 : -errno;
    }
    if (saved != EEXIST) {
        close(parent_fd);
        return -saved;
    }
    int after = fg_open_in_root(root_fd, rel, O_PATH | O_DIRECTORY | O_NOFOLLOW, 0);
    int close_rc = close(parent_fd) == 0 ? 0 : -errno;
    if (after >= 0) {
        close(after);
        return close_rc;
    }
    return after;
}

char *fg_realpath_in_root(int root_fd, const char *rel) {
    int fd = fg_open_in_root(root_fd, rel, O_PATH | O_DIRECTORY, 0);
    if (fd < 0) {
        return NULL;
    }
    char proc[64];
    snprintf(proc, sizeof(proc), "/proc/self/fd/%d", fd);
    char link[4096];
    ssize_t n = readlink(proc, link, sizeof(link) - 1);
    close(fd);
    if (n < 0) {
        return NULL;
    }
    link[n] = '\0';
    return strdup(link);
}

static int fg_rm_dir_fd(int fd) {
    DIR *dir = fdopendir(fd);
    if (dir == NULL) {
        int e = errno;
        close(fd);
        return -e;
    }
    int rc = 0;
    for (;;) {
        errno = 0;
        struct dirent *ent = readdir(dir);
        if (ent == NULL) {
            if (errno != 0) {
                rc = -errno;
            }
            break;
        }
        if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) {
            continue;
        }
        char *name = strdup(ent->d_name);
        if (name == NULL) {
            rc = -ENOMEM;
            break;
        }
        int dfd = dirfd(dir);
        struct stat st;
        if (fstatat(dfd, name, &st, AT_SYMLINK_NOFOLLOW) != 0) {
            rc = -errno;
        } else if (S_ISDIR(st.st_mode)) {
            int child = openat(dfd, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (child < 0) {
                rc = -errno;
            } else {
                rc = fg_rm_dir_fd(child);
                if (rc == 0 && unlinkat(dfd, name, AT_REMOVEDIR) != 0) {
                    rc = -errno;
                }
            }
        } else if (unlinkat(dfd, name, 0) != 0) {
            rc = -errno;
        }
        free(name);
        if (rc != 0) {
            break;
        }
    }
    closedir(dir);
    return rc;
}

int fg_rmtree(const char *path) {
    if (path == NULL || path[0] == '\0') {
        return -EINVAL;
    }
    char *copy = strdup(path);
    if (copy == NULL) {
        return -ENOMEM;
    }
    size_t n = strlen(copy);
    while (n > 1 && copy[n - 1] == '/') {
        copy[--n] = '\0';
    }
    if (strcmp(copy, "/") == 0) {
        free(copy);
        return -EINVAL;
    }
    char *slash = strrchr(copy, '/');
    char *parent;
    const char *leaf;
    if (slash == NULL) {
        parent = strdup(".");
        leaf = copy;
    } else if (slash == copy) {
        parent = strdup("/");
        leaf = copy + 1;
    } else {
        *slash = '\0';
        parent = strdup(copy);
        leaf = slash + 1;
    }
    if (parent == NULL) {
        free(copy);
        return -ENOMEM;
    }
    int pfd = open(parent, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    int saved = errno;
    free(parent);
    if (pfd < 0) {
        free(copy);
        return saved == ENOENT ? 0 : -saved;
    }
    int rc = 0;
    struct stat st;
    if (fstatat(pfd, leaf, &st, AT_SYMLINK_NOFOLLOW) != 0) {
        rc = errno == ENOENT ? 0 : -errno;
    } else if (S_ISDIR(st.st_mode)) {
        int dfd = openat(pfd, leaf, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        if (dfd < 0) {
            rc = -errno;
        } else {
            rc = fg_rm_dir_fd(dfd);
            if (rc == 0 && unlinkat(pfd, leaf, AT_REMOVEDIR) != 0) {
                rc = -errno;
            }
        }
    } else if (unlinkat(pfd, leaf, 0) != 0) {
        rc = -errno;
    }
    close(pfd);
    free(copy);
    return rc;
}
