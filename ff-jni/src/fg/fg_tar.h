#ifndef FG_TAR_H
#define FG_TAR_H

#include <stdbool.h>
#include <stddef.h>

#define FG_TAR_BLOCK 512
#define FG_NAME_MAX_LEN 4096

/* Structural limits, independent of the Java-side OCI policy quotas. */
#define FG_MAX_PAX_BYTES (1024 * 1024)
#define FG_MAX_ENTRY_BYTES (64LL * 1024 * 1024 * 1024)

typedef struct {
    char long_name[FG_NAME_MAX_LEN + 1];
    char long_link[FG_NAME_MAX_LEN + 1];
    char pax_path[FG_NAME_MAX_LEN];
    char pax_link[FG_NAME_MAX_LEN];
    long long pax_size;
    bool has_long_name;
    bool has_long_link;
    bool has_pax_path;
    bool has_pax_link;
    bool has_pax_size;
} fg_tar_meta;

int fg_read_exact(int fd, void *buf, size_t n);
int fg_read_block(int fd, void *buf, size_t n);
int fg_parse_tar_number(const unsigned char *p, size_t len, long long max, long long *out);
bool fg_is_zero_block(const unsigned char *hdr);
int fg_verify_checksum(const unsigned char *hdr);
int fg_split_parent_checked(const char *rel, char *parent, size_t plen, char *leaf, size_t llen);
int fg_skip_padding(int fd, long long size);
int fg_skip_entry_data(int fd, long long size);
int fg_read_entry_data(int fd, long long size, char *out, size_t out_len);
void fg_tar_meta_reset(fg_tar_meta *meta);
int fg_parse_pax(const char *buf, size_t len, fg_tar_meta *meta);

#endif
