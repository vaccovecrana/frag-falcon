#ifndef FG_REMOVE_H
#define FG_REMOVE_H

/* Removes a path inside root without following symlinks. Returns 0 or -errno. */
int fg_remove_in_root(int root_fd, const char *path);

/* Clears all entries inside dir while keeping dir itself. Returns 0 or -errno. */
int fg_clear_dir(int root_fd, const char *dir);

#endif
