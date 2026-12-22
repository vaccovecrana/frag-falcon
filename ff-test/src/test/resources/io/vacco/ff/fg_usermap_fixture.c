#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "fg_nsmap.h"

#define main fg_usermap_prod_main
#include "fg_usermap.c"
#undef main

static unsigned long parse_u(const char *s) {
    char *end = NULL;
    errno = 0;
    unsigned long value = strtoul(s, &end, 10);
    if (errno != 0 || end == s || *end != '\0') {
        fprintf(stderr, "invalid number: %s\n", s);
        exit(2);
    }
    return value;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: fg_usermap_fixture <dump|write-single|write-target|write-file> ...\n");
        return 2;
    }
    if (strcmp(argv[1], "dump") == 0 && argc == 7) {
        uid_t uid = (uid_t) parse_u(argv[4]);
        gid_t gid = (gid_t) parse_u(argv[5]);
        const char *name = strcmp(argv[6], "-") == 0 ? NULL : argv[6];
        char umap[4096], gmap[4096], err[256];
        memset(err, 0, sizeof(err));
        int rc = build_maps(uid, gid, name, argv[2], argv[3],
                            umap, sizeof(umap), gmap, sizeof(gmap), err, sizeof(err));
        if (rc != 0) {
            printf("ERR %d %s\n", rc, err);
            return rc;
        }
        printf("UMAP\n%sGMAP\n%s", umap, gmap);
        return 0;
    }
    if (strcmp(argv[1], "write-single") == 0 && argc == 5) {
        const char *failed = NULL;
        int rc = fg_write_single_line_map_at(
            argv[2], (uid_t) parse_u(argv[3]), (gid_t) parse_u(argv[4]), &failed
        );
        if (rc != 0) {
            printf("ERR %d %s\n", -rc, failed != NULL ? failed : "?");
            return 1;
        }
        printf("OK\n");
        return 0;
    }
    if (strcmp(argv[1], "write-target") == 0 && argc == 3) {
        return write_target_maps(argv[2], "0 100000 1\n0 100001 65535\n",
                                 "0 100000 1\n0 100001 65535\n");
    }
    if (strcmp(argv[1], "write-file") == 0 && argc == 4) {
        int rc = fg_write_file_all(argv[2], argv[3]);
        if (rc != 0) {
            printf("ERR %d %s\n", -rc, strerror(-rc));
            return 1;
        }
        return 0;
    }
    fprintf(stderr, "invalid arguments\n");
    return 2;
}
