#define _GNU_SOURCE

#include "fg_extract.h"
#include "fg_root.h"
#include "fg_tar.h"
#include "fg_remove.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

/* Creates the parent dirs and opens the parent directory confined to root. */
static int open_parent(int root_fd, const char *path, char *leaf, size_t llen) {
    char parent[FG_NAME_MAX_LEN];
    int rc = fg_split_parent_checked(path, parent, sizeof(parent), leaf, llen);
    if (rc != 0) {
        return rc;
    }
    rc = fg_mkdir_in_root(root_fd, parent, 0755);
    if (rc != 0) {
        return rc;
    }
    return fg_open_in_root(root_fd, parent[0] ? parent : ".", O_PATH | O_DIRECTORY, 0);
}

static int make_dir(int root_fd, const char *path, int mode, int uid, int gid, bool preserve_owner) {
    int rc = fg_mkdir_in_root(root_fd, path, mode);
    if (rc != 0) {
        return rc;
    }
    char leaf[FG_NAME_MAX_LEN];
    int parent_fd = open_parent(root_fd, path, leaf, sizeof(leaf));
    if (parent_fd < 0) {
        return parent_fd;
    }
    int dir_fd = openat(parent_fd, leaf, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    int saved = errno;
    if (close(parent_fd) != 0 && dir_fd >= 0) {
        close(dir_fd);
        return -errno;
    }
    if (dir_fd < 0) {
        return -saved;
    }
    int result = 0;
    if (preserve_owner && fchown(dir_fd, uid, gid) != 0) {
        result = -errno;
    }
    if (result == 0 && fchmod(dir_fd, mode & 07777) != 0) {
        result = -errno;
    }
    if (close(dir_fd) != 0 && result == 0) {
        result = -errno;
    }
    return result;
}

static int make_file(int root_fd, const char *path, int mode, int uid, int gid,
                     bool preserve_owner, int tar_fd, long long size) {
    char leaf[FG_NAME_MAX_LEN];
    int parent_fd = open_parent(root_fd, path, leaf, sizeof(leaf));
    if (parent_fd < 0) {
        return parent_fd;
    }
    int result = 0;
    if (unlinkat(parent_fd, leaf, 0) != 0 && errno != ENOENT) {
        result = -errno;
    }
    int fd = -1;
    if (result == 0) {
        fd = openat(parent_fd, leaf, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC,
                    mode & 07777);
        if (fd < 0) {
            result = -errno;
        }
    }
    int saved_parent_close = close(parent_fd) == 0 ? 0 : -errno;
    if (result == 0 && saved_parent_close != 0) {
        result = saved_parent_close;
    }
    if (result != 0) {
        if (fd >= 0) {
            close(fd);
        }
        return result;
    }
    if (preserve_owner && fchown(fd, uid, gid) != 0) {
        result = -errno;
    }
    if (result == 0 && fchmod(fd, mode & 07777) != 0) {
        result = -errno;
    }
    if (result != 0) {
        close(fd);
        return result;
    }

    char buf[65536];
    long long remaining = size;
    while (remaining > 0) {
        size_t want = (size_t) (remaining > (long long) sizeof(buf) ? (long long) sizeof(buf) : remaining);
        int rc = fg_read_exact(tar_fd, buf, want);
        if (rc != 0) {
            close(fd);
            return rc;
        }
        size_t off = 0;
        while (off < want) {
            ssize_t w = write(fd, buf + off, want - off);
            if (w < 0) {
                if (errno == EINTR) {
                    continue;
                }
                int werr = errno;
                close(fd);
                return -werr;
            }
            if (w == 0) {
                close(fd);
                return -EIO;
            }
            off += (size_t) w;
        }
        remaining -= (long long) want;
    }
    return close(fd) == 0 ? 0 : -errno;
}

static int make_symlink(int root_fd, const char *path, const char *target,
                        int uid, int gid, bool preserve_owner) {
    char leaf[FG_NAME_MAX_LEN];
    int parent_fd = open_parent(root_fd, path, leaf, sizeof(leaf));
    if (parent_fd < 0) {
        return parent_fd;
    }
    int result = 0;
    if (unlinkat(parent_fd, leaf, 0) != 0 && errno != ENOENT) {
        result = -errno;
    }
    if (result == 0 && symlinkat(target, parent_fd, leaf) != 0) {
        result = -errno;
    }
    if (result == 0 && preserve_owner
        && fchownat(parent_fd, leaf, uid, gid, AT_SYMLINK_NOFOLLOW) != 0) {
        result = -errno;
    }
    if (close(parent_fd) != 0 && result == 0) {
        result = -errno;
    }
    return result;
}

static int make_hardlink(int root_fd, const char *path, const char *target_rel) {
    int source_fd = fg_open_in_root(root_fd, target_rel, O_PATH | O_NOFOLLOW, 0);
    if (source_fd < 0) {
        return source_fd;
    }
    char leaf[FG_NAME_MAX_LEN];
    int parent_fd = open_parent(root_fd, path, leaf, sizeof(leaf));
    if (parent_fd < 0) {
        close(source_fd);
        return parent_fd;
    }
    int result = 0;
    if (unlinkat(parent_fd, leaf, 0) != 0 && errno != ENOENT) {
        result = -errno;
    }
    if (result == 0 && linkat(source_fd, "", parent_fd, leaf, AT_EMPTY_PATH) != 0) {
        result = -errno;
    }
    if (close(parent_fd) != 0 && result == 0) {
        result = -errno;
    }
    close(source_fd);
    return result;
}

static int contains_dotdot(const char *path) {
    const char *p = path;
    while (*p) {
        if (p[0] == '.' && p[1] == '.' && (p[2] == '\0' || p[2] == '/') && (p == path || p[-1] == '/')) {
            return 1;
        }
        p++;
    }
    return 0;
}

static int copy_path(char *dst, size_t dst_len, const char *src) {
    size_t n = strlen(src);
    if (n >= dst_len) {
        return -ENAMETOOLONG;
    }
    memcpy(dst, src, n + 1);
    return 0;
}

int fg_extract_tar(int root_fd, const char *tar_path) {
    int fd = open(tar_path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return -errno;
    }

    unsigned char hdr[FG_TAR_BLOCK];
    fg_tar_meta meta;
    memset(&meta, 0, sizeof(meta));
    bool preserve_owner = geteuid() == 0;

    int result = 0;
    for (;;) {
        int rb = fg_read_block(fd, hdr, FG_TAR_BLOCK);
        if (rb == 0) {
            /* EOF before the two-block end-of-archive marker. */
            result = -EIO;
            break;
        }
        if (rb < 0) {
            result = rb;
            break;
        }
        if (fg_is_zero_block(hdr)) {
            rb = fg_read_block(fd, hdr, FG_TAR_BLOCK);
            if (rb != 1) {
                result = rb < 0 ? rb : -EIO;
                break;
            }
            if (!fg_is_zero_block(hdr)) {
                result = -EINVAL;
                break;
            }
            break;
        }

        int rc = fg_verify_checksum(hdr);
        if (rc != 0) {
            result = rc;
            break;
        }
        char type = (char) hdr[156];
        long long size;
        rc = fg_parse_tar_number(hdr + 124, 12, FG_MAX_ENTRY_BYTES, &size);
        if (rc != 0) {
            result = rc;
            break;
        }

        if (type == 'L' || type == 'K') {
            if (size > FG_NAME_MAX_LEN) {
                result = -ENAMETOOLONG;
                break;
            }
            char *dst = (type == 'L') ? meta.long_name : meta.long_link;
            rc = fg_read_entry_data(fd, size, dst, FG_NAME_MAX_LEN + 1);
            if (rc != 0) {
                result = rc;
                break;
            }
            if (strlen(dst) >= FG_NAME_MAX_LEN) {
                result = -ENAMETOOLONG;
                break;
            }
            if (type == 'L') {
                meta.has_long_name = true;
            } else {
                meta.has_long_link = true;
            }
            continue;
        }
        if (type == 'x' || type == 'g') {
            if (size > FG_MAX_PAX_BYTES) {
                result = -EFBIG;
                break;
            }
            char *buf = malloc((size_t) size + 1);
            if (buf == NULL) {
                result = -ENOMEM;
                break;
            }
            rc = fg_read_entry_data(fd, size, buf, (size_t) size + 1);
            if (rc != 0) {
                free(buf);
                result = rc;
                break;
            }
            if (type == 'x') {
                rc = fg_parse_pax(buf, (size_t) size, &meta);
            } else {
                fg_tar_meta scratch;
                memset(&scratch, 0, sizeof(scratch));
                rc = fg_parse_pax(buf, (size_t) size, &scratch);
            }
            free(buf);
            if (rc != 0) {
                result = rc;
                break;
            }
            continue;
        }

        char name[FG_NAME_MAX_LEN];
        char link[FG_NAME_MAX_LEN];
        char hdr_name[101];
        memcpy(hdr_name, hdr, 100);
        hdr_name[100] = '\0';

        int prc;
        if (meta.has_long_name) {
            prc = copy_path(name, sizeof(name), meta.long_name);
        } else if (meta.has_pax_path) {
            prc = copy_path(name, sizeof(name), meta.pax_path);
        } else {
            char prefix[156];
            memcpy(prefix, hdr + 345, 155);
            prefix[155] = '\0';
            if (prefix[0] != '\0' && strncmp((char *) hdr + 257, "ustar", 5) == 0) {
                size_t plen = strlen(prefix);
                size_t nlen = strlen(hdr_name);
                if (plen + 1 + nlen >= FG_NAME_MAX_LEN) {
                    prc = -ENAMETOOLONG;
                } else {
                    memcpy(name, prefix, plen);
                    name[plen] = '/';
                    memcpy(name + plen + 1, hdr_name, nlen + 1);
                    prc = 0;
                }
            } else {
                prc = copy_path(name, sizeof(name), hdr_name);
            }
        }
        if (prc != 0) {
            result = prc;
            break;
        }
        if (meta.has_long_link) {
            prc = copy_path(link, sizeof(link), meta.long_link);
        } else if (meta.has_pax_link) {
            prc = copy_path(link, sizeof(link), meta.pax_link);
        } else {
            memcpy(link, hdr + 157, 100);
            link[100] = '\0';
            prc = 0;
        }
        if (prc != 0) {
            result = prc;
            break;
        }
        long long entry_size = meta.has_pax_size ? meta.pax_size : size;
        if (entry_size < 0 || entry_size > FG_MAX_ENTRY_BYTES) {
            result = -EFBIG;
            break;
        }
        fg_tar_meta_reset(&meta);

        long long mode_val, uid_val, gid_val;
        rc = fg_parse_tar_number(hdr + 100, 8, INT_MAX, &mode_val);
        if (rc != 0) {
            result = rc;
            break;
        }
        rc = fg_parse_tar_number(hdr + 108, 8, INT_MAX, &uid_val);
        if (rc != 0) {
            result = rc;
            break;
        }
        rc = fg_parse_tar_number(hdr + 116, 8, INT_MAX, &gid_val);
        if (rc != 0) {
            result = rc;
            break;
        }
        int mode = (int) mode_val;
        int uid = (int) uid_val;
        int gid = (int) gid_val;

        /* Reject unsafe entry paths: absolute paths or ".." components.
         * Symlink targets are stored verbatim (e.g. /etc/mtab -> ../proc/mounts),
         * so only hardlink sources are additionally checked. */
        if (name[0] == '/' || contains_dotdot(name)
            || (type == '1' && (link[0] == '/' || contains_dotdot(link)))) {
            result = -EINVAL;
            break;
        }

        /* Whiteouts (OCI): delete the named path instead of creating an entry. */
        const char *base = strrchr(name, '/');
        base = base ? base + 1 : name;
        if (strcmp(base, ".wh..wh..opq") == 0) {
            char parent[FG_NAME_MAX_LEN];
            char leaf[FG_NAME_MAX_LEN];
            rc = fg_split_parent_checked(name, parent, sizeof(parent), leaf, sizeof(leaf));
            if (rc != 0) {
                result = rc;
                break;
            }
            rc = fg_clear_dir(root_fd, parent);
            if (rc != 0) {
                result = rc;
                break;
            }
            rc = fg_skip_entry_data(fd, entry_size);
            if (rc != 0) {
                result = rc;
                break;
            }
            continue;
        }
        if (strncmp(base, ".wh.", 4) == 0) {
            if (base[4] == '\0') {
                result = -EINVAL;
                break;
            }
            char target[FG_NAME_MAX_LEN];
            size_t plen = (size_t) (base - name);
            size_t rest = strlen(base + 4);
            if (plen + rest >= sizeof(target)) {
                result = -ENAMETOOLONG;
                break;
            }
            memcpy(target, name, plen);
            memcpy(target + plen, base + 4, rest + 1);
            rc = fg_remove_in_root(root_fd, target);
            if (rc != 0) {
                result = rc;
                break;
            }
            rc = fg_skip_entry_data(fd, entry_size);
            if (rc != 0) {
                result = rc;
                break;
            }
            continue;
        }

        /* Owner-write normalization. The hypervisor/launcher run as an
         * unprivileged user, so guest-root writes are checked against that
         * user's host DAC. Add only the owner bits: writable files and
         * owner-rwx directories, so containers can rewrite read-only files
         * (e.g. /etc/resolv.conf) and initialize system paths at boot, like a
         * writable container layer. Ownership/group/other bits are unchanged. */
        if (type == '5') {
            mode |= S_IRWXU;
        } else if (type == '0' || type == '\0' || type == '7') {
            mode |= S_IWUSR;
        }

        bool file_data_consumed = false;
        if (type == '5') {
            result = make_dir(root_fd, name, mode, uid, gid, preserve_owner);
        } else if (type == '2') {
            result = make_symlink(root_fd, name, link, uid, gid, preserve_owner);
        } else if (type == '1') {
            result = make_hardlink(root_fd, name, link);
        } else if (type == '0' || type == '\0' || type == '7') {
            result = make_file(root_fd, name, mode, uid, gid, preserve_owner, fd, entry_size);
            file_data_consumed = true;
        } else {
            /* char/block/fifo or unknown: skip (no mknod). */
            result = fg_skip_entry_data(fd, entry_size);
            if (result != 0) {
                break;
            }
            continue;
        }
        if (result != 0) {
            break;
        }
        rc = file_data_consumed ? fg_skip_padding(fd, entry_size) : fg_skip_entry_data(fd, entry_size);
        if (rc != 0) {
            result = rc;
            break;
        }
    }

    close(fd);
    return result;
}
