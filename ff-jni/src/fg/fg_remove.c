#include "fg_remove.h"
#include "fg_root.h"
#include "fg_tar.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#define FG_MAX_REMOVE_DEPTH 256

typedef struct {
    char **items;
    size_t count;
    size_t cap;
} name_list;

static void name_list_free(name_list *names) {
    for (size_t i = 0; i < names->count; i++) {
        free(names->items[i]);
    }
    free(names->items);
    names->items = NULL;
    names->count = 0;
    names->cap = 0;
}

static int name_list_add(name_list *names, const char *name) {
    if (names->count == names->cap) {
        size_t ncap = names->cap == 0 ? 32 : names->cap * 2;
        if (ncap < names->cap || ncap > SIZE_MAX / sizeof(char *)) {
            return -ENOMEM;
        }
        char **next = realloc(names->items, ncap * sizeof(char *));
        if (next == NULL) {
            return -ENOMEM;
        }
        names->items = next;
        names->cap = ncap;
    }
    char *copy = strdup(name);
    if (copy == NULL) {
        return -ENOMEM;
    }
    names->items[names->count++] = copy;
    return 0;
}

static int read_dir_names(int dir_fd, name_list *names) {
    int scan_fd = openat(dir_fd, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (scan_fd < 0) {
        return -errno;
    }
    DIR *dir = fdopendir(scan_fd);
    if (dir == NULL) {
        int saved = errno;
        close(scan_fd);
        return -saved;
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
        rc = name_list_add(names, ent->d_name);
        if (rc != 0) {
            break;
        }
    }
    if (closedir(dir) != 0 && rc == 0) {
        rc = -errno;
    }
    return rc;
}

static int remove_at(int parent_fd, const char *name, unsigned depth) {
    if (depth > FG_MAX_REMOVE_DEPTH) {
        return -ENAMETOOLONG;
    }
    struct stat st;
    if (fstatat(parent_fd, name, &st, AT_SYMLINK_NOFOLLOW) != 0) {
        return errno == ENOENT ? 0 : -errno;
    }
    if (S_ISDIR(st.st_mode)) {
        int dir_fd = openat(parent_fd, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        if (dir_fd < 0) {
            return errno == ENOENT ? 0 : -errno;
        }
        name_list children = {0};
        int rc = read_dir_names(dir_fd, &children);
        for (size_t i = 0; rc == 0 && i < children.count; i++) {
            rc = remove_at(dir_fd, children.items[i], depth + 1);
        }
        name_list_free(&children);
        if (close(dir_fd) != 0 && rc == 0) {
            rc = -errno;
        }
        if (rc != 0) {
            return rc;
        }
        if (unlinkat(parent_fd, name, AT_REMOVEDIR) != 0) {
            return errno == ENOENT ? 0 : -errno;
        }
        return 0;
    }
    if (unlinkat(parent_fd, name, 0) != 0) {
        return errno == ENOENT ? 0 : -errno;
    }
    return 0;
}

int fg_remove_in_root(int root_fd, const char *path) {
    if (path == NULL || path[0] == '\0') {
        return -EINVAL;
    }
    char parent[FG_NAME_MAX_LEN];
    char leaf[FG_NAME_MAX_LEN];
    int rc = fg_split_parent_checked(path, parent, sizeof(parent), leaf, sizeof(leaf));
    if (rc != 0) {
        return rc;
    }
    const char *parent_rel = parent[0] ? parent : ".";
    int parent_fd = fg_open_in_root(root_fd, parent_rel, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
    if (parent_fd < 0) {
        return parent_fd == -ENOENT ? 0 : parent_fd;
    }
    rc = remove_at(parent_fd, leaf, 0);
    if (close(parent_fd) != 0 && rc == 0) {
        rc = -errno;
    }
    return rc;
}

int fg_clear_dir(int root_fd, const char *dir) {
    const char *rel = (dir != NULL && dir[0] != '\0') ? dir : ".";
    int dir_fd = fg_open_in_root(root_fd, rel, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
    if (dir_fd < 0) {
        return dir_fd == -ENOENT ? 0 : dir_fd;
    }
    name_list names = {0};
    int rc = read_dir_names(dir_fd, &names);
    for (size_t i = 0; rc == 0 && i < names.count; i++) {
        rc = remove_at(dir_fd, names.items[i], 0);
    }
    name_list_free(&names);
    if (close(dir_fd) != 0 && rc == 0) {
        rc = -errno;
    }
    return rc;
}

