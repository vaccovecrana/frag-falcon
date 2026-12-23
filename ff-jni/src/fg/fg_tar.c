#include "fg_tar.h"

#include <errno.h>
#include <limits.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

int fg_read_exact(int fd, void *buf, size_t n) {
    size_t off = 0;
    while (off < n) {
        ssize_t r = read(fd, (char *) buf + off, n - off);
        if (r < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -errno;
        }
        if (r == 0) {
            return -EIO;
        }
        off += (size_t) r;
    }
    return 0;
}

/* Returns 1 for a full block, 0 for clean EOF before any byte, -EIO for a
 * partial block/EOF, or another negative errno. */
int fg_read_block(int fd, void *buf, size_t n) {
    size_t off = 0;
    while (off < n) {
        ssize_t r = read(fd, (char *) buf + off, n - off);
        if (r < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -errno;
        }
        if (r == 0) {
            return off == 0 ? 0 : -EIO;
        }
        off += (size_t) r;
    }
    return 1;
}

int fg_parse_tar_number(const unsigned char *p, size_t len, long long max, long long *out) {
    if (len == 0 || max < 0) {
        return -EINVAL;
    }
    if (p[0] & 0x80) {
        /* Base-256 encoding. Only the canonical positive marker 0x80 is
         * accepted; negative/sign-extended values are rejected. */
        if (p[0] != 0x80) {
            return -EINVAL;
        }
        unsigned long long limit = (unsigned long long) max;
        unsigned long long v = 0;
        for (size_t i = 1; i < len; i++) {
            if (v > (limit >> 8)) {
                return -EFBIG;
            }
            v = (v << 8) | (unsigned long long) p[i];
            if (v > limit) {
                return -EFBIG;
            }
        }
        *out = (long long) v;
        return 0;
    }

    size_t i = 0;
    while (i < len && (p[i] == ' ' || p[i] == '\0')) {
        i++;
    }
    if (i == len) {
        return -EINVAL;
    }
    unsigned long long limit = (unsigned long long) max;
    unsigned long long v = 0;
    bool digits = false;
    while (i < len && p[i] >= '0' && p[i] <= '7') {
        unsigned long long d = (unsigned long long) (p[i] - '0');
        if (d > limit || v > (limit - d) / 8) {
            return -EFBIG;
        }
        v = v * 8 + d;
        digits = true;
        i++;
    }
    if (!digits) {
        return -EINVAL;
    }
    while (i < len && (p[i] == ' ' || p[i] == '\0')) {
        i++;
    }
    if (i != len) {
        return -EINVAL;
    }
    *out = (long long) v;
    return 0;
}

bool fg_is_zero_block(const unsigned char *hdr) {
    for (int i = 0; i < FG_TAR_BLOCK; i++) {
        if (hdr[i] != 0) {
            return false;
        }
    }
    return true;
}

int fg_verify_checksum(const unsigned char *hdr) {
    unsigned long long unsigned_sum = 0;
    long long signed_sum = 0;
    for (int i = 0; i < FG_TAR_BLOCK; i++) {
        unsigned char b = (i >= 148 && i < 156) ? (unsigned char) ' ' : hdr[i];
        unsigned_sum += b;
        signed_sum += (signed char) b;
    }
    long long stored;
    int rc = fg_parse_tar_number(hdr + 148, 8, LLONG_MAX, &stored);
    if (rc != 0) {
        return rc;
    }
    if ((unsigned long long) stored == unsigned_sum || stored == signed_sum) {
        return 0;
    }
    return -EINVAL;
}

int fg_split_parent_checked(const char *rel, char *parent, size_t plen, char *leaf, size_t llen) {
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
    const char *leaf_src;
    size_t parent_len, leaf_len;
    if (slash == (size_t) -1) {
        parent_len = 0;
        leaf_src = rel;
        leaf_len = n;
    } else {
        parent_len = slash;
        leaf_src = rel + slash + 1;
        leaf_len = n - slash - 1;
    }
    if (parent_len >= plen || leaf_len >= llen) {
        return -ENAMETOOLONG;
    }
    if (parent_len > 0) {
        memcpy(parent, rel, parent_len);
    }
    parent[parent_len] = '\0';
    if (leaf_len > 0) {
        memcpy(leaf, leaf_src, leaf_len);
    }
    leaf[leaf_len] = '\0';
    return 0;
}

int fg_skip_padding(int fd, long long size) {
    if (size < 0 || size > FG_MAX_ENTRY_BYTES) {
        return -EINVAL;
    }
    long long pad = (FG_TAR_BLOCK - (size % FG_TAR_BLOCK)) % FG_TAR_BLOCK;
    if (pad == 0) {
        return 0;
    }
    char buf[FG_TAR_BLOCK];
    return fg_read_exact(fd, buf, (size_t) pad);
}

int fg_skip_entry_data(int fd, long long size) {
    if (size < 0 || size > FG_MAX_ENTRY_BYTES) {
        return -EINVAL;
    }
    char buf[65536];
    long long rem = size;
    while (rem > 0) {
        size_t want = (size_t) (rem > (long long) sizeof(buf) ? (long long) sizeof(buf) : rem);
        int rc = fg_read_exact(fd, buf, want);
        if (rc != 0) {
            return rc;
        }
        rem -= (long long) want;
    }
    return fg_skip_padding(fd, size);
}

/* Reads the complete metadata payload into out, which must have room for the
 * terminating NUL, then discards its padding. */
int fg_read_entry_data(int fd, long long size, char *out, size_t out_len) {
    if (size < 0 || out_len == 0 || (unsigned long long) size >= (unsigned long long) out_len) {
        return -EFBIG;
    }
    int rc = fg_read_exact(fd, out, (size_t) size);
    if (rc != 0) {
        return rc;
    }
    out[(size_t) size] = '\0';
    return fg_skip_padding(fd, size);
}

void fg_tar_meta_reset(fg_tar_meta *meta) {
    meta->has_long_name = false;
    meta->has_long_link = false;
    meta->has_pax_path = false;
    meta->has_pax_link = false;
    meta->has_pax_size = false;
    meta->pax_size = 0;
}

int fg_parse_pax(const char *buf, size_t len, fg_tar_meta *meta) {
    size_t off = 0;
    while (off < len) {
        size_t start = off;
        if (buf[off] < '0' || buf[off] > '9') {
            return -EINVAL;
        }
        unsigned long long rec_len = 0;
        while (off < len && buf[off] >= '0' && buf[off] <= '9') {
            unsigned long long d = (unsigned long long) (buf[off] - '0');
            if (rec_len > (ULLONG_MAX - d) / 10) {
                return -EINVAL;
            }
            rec_len = rec_len * 10 + d;
            if (rec_len > (unsigned long long) (len - start)) {
                return -EINVAL;
            }
            off++;
        }
        if (off >= len || buf[off] != ' ') {
            return -EINVAL;
        }
        off++;
        size_t rec_end = start + (size_t) rec_len;
        if (rec_end <= off || rec_end > len) {
            return -EINVAL;
        }
        if (buf[rec_end - 1] != '\n') {
            return -EINVAL;
        }
        const char *body = buf + off;
        size_t body_len = rec_end - off - 1;
        const char *eq = memchr(body, '=', body_len);
        if (eq == NULL) {
            return -EINVAL;
        }
        size_t klen = (size_t) (eq - body);
        if (klen == 0) {
            return -EINVAL;
        }
        if (memchr(body, '\0', klen) != NULL) {
            return -EINVAL;
        }
        const char *val = eq + 1;
        size_t vlen = body_len - klen - 1;
        if (klen == 4 && memcmp(body, "path", 4) == 0) {
            if (memchr(val, '\0', vlen) != NULL) {
                return -EINVAL;
            }
            if (vlen >= FG_NAME_MAX_LEN) {
                return -ENAMETOOLONG;
            }
            memcpy(meta->pax_path, val, vlen);
            meta->pax_path[vlen] = '\0';
            meta->has_pax_path = true;
        } else if (klen == 8 && memcmp(body, "linkpath", 8) == 0) {
            if (memchr(val, '\0', vlen) != NULL) {
                return -EINVAL;
            }
            if (vlen >= FG_NAME_MAX_LEN) {
                return -ENAMETOOLONG;
            }
            memcpy(meta->pax_link, val, vlen);
            meta->pax_link[vlen] = '\0';
            meta->has_pax_link = true;
        } else if (klen == 4 && memcmp(body, "size", 4) == 0) {
            if (vlen == 0) {
                return -EINVAL;
            }
            unsigned long long value = 0;
            unsigned long long limit = (unsigned long long) FG_MAX_ENTRY_BYTES;
            for (size_t i = 0; i < vlen; i++) {
                if (val[i] < '0' || val[i] > '9') {
                    return -EINVAL;
                }
                unsigned long long d = (unsigned long long) (val[i] - '0');
                if (d > limit || value > (limit - d) / 10) {
                    return -EFBIG;
                }
                value = value * 10 + d;
            }
            meta->pax_size = (long long) value;
            meta->has_pax_size = true;
        }
        off = rec_end;
    }
    return 0;
}

