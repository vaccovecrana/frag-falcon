#ifndef FG_EXTRACT_H
#define FG_EXTRACT_H

/*
 * Extracts a (uncompressed) tar archive into `root_fd` using only
 * openat2(RESOLVE_IN_ROOT)-confined path operations. Symlink targets are stored
 * verbatim; entry paths (and hardlink sources) can never escape the root.
 * Extraction is fail-closed: headers/checksums, PAX records and numeric sizes
 * are validated with bounded reads/allocations, truncated archives are
 * rejected, and whiteout removal checks errors and bounds recursion depth.
 * Unprivileged extraction remaps ownership to the extractor (guest root);
 * root extraction preserves declared ownership with checked chown/chmod calls.
 *
 * Returns 0 on success, or a negative errno on the first unsafe/invalid entry.
 */
int fg_extract_tar(int root_fd, const char *tar_path);

#endif
