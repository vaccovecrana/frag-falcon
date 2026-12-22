#ifndef FG_NSMAP_H
#define FG_NSMAP_H

#include <sys/types.h>

enum {
    FG_USERMAP_EXIT_OK = 0,
    FG_USERMAP_EXIT_USAGE = 2,
    FG_USERMAP_EXIT_TARGET = 3,
    FG_USERMAP_EXIT_NO_RANGE = 5,
    FG_USERMAP_EXIT_SYNC = 6,
    FG_USERMAP_EXIT_MAP_TOO_LARGE = 7,
    FG_USERMAP_EXIT_UID_MAP = 8,
    FG_USERMAP_EXIT_GID_MAP = 9,
    FG_USERMAP_EXIT_SETGROUPS = 10,
    FG_USERMAP_EXIT_SUBID_IO = 11
};

int fg_write_file_all(const char *path, const char *data);
int fg_write_single_line_map_at(const char *proc_dir, uid_t uid, gid_t gid, const char **failed_file);

#endif
