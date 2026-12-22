#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#include <libkrun.h>
#include <libkrun_init.h>

#include "../fg/fg_tap.h"
#include "../fg/fg_root.h"
#include "../fg/fg_nsmap.h"

#define MAX_ITEMS 4096
#define FG_LOG_LINES_DEFAULT 4096
#define FG_LOG_LINES_MAX (1 << 20)
#define FG_VCPUS_MIN 1
#define FG_VCPUS_MAX 64
#define FG_RAM_MIB_MIN 128
#define FG_RAM_MIB_MAX 65536
#define FG_MAC_PREFIX_0 0x52
#define FG_MAC_PREFIX_1 0x54
#define FG_MAC_PREFIX_2 0x00
#define FG_PATH_MAX 4096

/* virtio-net feature bits accepted for the TAP backend (see chroot_vm.c). */
#define FG_COMPAT_NET_FEATURES ((1u << 0) | (1u << 1) | (1u << 7) | (1u << 10) | (1u << 11) | (1u << 14))

typedef struct {
    const char *host;
    const char *guest;
    int read_only;
} volume_t;

static const char *rootfs_dir = NULL;
static const char *rootfs_tag = "/dev/root";
static const char *workdir = "/";
static int vcpus = 1;
static int ram_mib = 256;

static const char *tap_name = NULL;
static const char *bridge_name = NULL;
static const char *vm_id_arg = NULL;
static int tap_up = 0;
static int tap_down = 0;
static const char *rm_tree_path = NULL;
static int dhcp_enabled = 1;
static int foreground = 0;
static const char *log_file = NULL;
static int log_lines = FG_LOG_LINES_DEFAULT;
static unsigned char guest_mac[6];
static int mac_set = 0;

static const char *envs[MAX_ITEMS];
static int env_count = 0;

static volume_t volumes[MAX_ITEMS];
static int volume_count = 0;

static const char *command[MAX_ITEMS];
static int command_count = 0;

static void die(const char *msg) {
    fprintf(stderr, "[fg-vmm] %s\n", msg);
    exit(125);
}

static int parse_int_range(const char *opt, const char *value, int min, int max) {
    char *end = NULL;
    errno = 0;
    long v = strtol(value, &end, 10);
    if (errno != 0 || end == value || *end != '\0' || v < min || v > max) {
        fprintf(stderr, "[fg-vmm] invalid %s value '%s' (expected %d..%d)\n",
                opt, value, min, max);
        exit(125);
    }
    return (int) v;
}

static int has_control_char(const char *s) {
    for (const unsigned char *p = (const unsigned char *) s; *p; p++) {
        if (*p < 0x20 || *p == 0x7f) {
            return 1;
        }
    }
    return 0;
}

static int has_dotdot_segment(const char *path) {
    const char *p = path;
    while (*p) {
        while (*p == '/') {
            p++;
        }
        const char *start = p;
        while (*p && *p != '/') {
            p++;
        }
        if ((size_t) (p - start) == 2 && start[0] == '.' && start[1] == '.') {
            return 1;
        }
    }
    return 0;
}

static void require_guest_path(const char *opt, const char *path) {
    if (path == NULL || path[0] != '/' || strlen(path) >= FG_PATH_MAX
        || has_control_char(path) || has_dotdot_segment(path)) {
        fprintf(stderr,
                "[fg-vmm] invalid %s '%s' (must be an absolute path under %d bytes without '..' or control characters)\n",
                opt, path != NULL ? path : "", FG_PATH_MAX);
        exit(125);
    }
}

static int is_root_guest_path(const char *path) {
    const char *p = path;
    while (*p) {
        while (*p == '/') {
            p++;
        }
        if (*p == '\0') {
            break;
        }
        const char *start = p;
        while (*p && *p != '/') {
            p++;
        }
        if (!((size_t) (p - start) == 1 && start[0] == '.')) {
            return 0;
        }
    }
    return 1;
}

static void require_volume_guest(const char *guest) {
    require_guest_path("--volume guest", guest);
    if (is_root_guest_path(guest)) {
        fprintf(stderr, "[fg-vmm] invalid --volume guest path '%s' (must not be root)\n", guest);
        exit(125);
    }
}

static void require_volume_host(const char *host) {
    struct stat st;
    if (host == NULL || host[0] != '/' || strlen(host) >= FG_PATH_MAX || has_control_char(host)) {
        fprintf(stderr,
                "[fg-vmm] invalid --volume host path '%s' (must be an absolute path without control characters)\n",
                host != NULL ? host : "");
        exit(125);
    }
    if (stat(host, &st) != 0) {
        fprintf(stderr, "[fg-vmm] invalid --volume host path '%s': %s\n", host, strerror(errno));
        exit(125);
    }
    if (!S_ISDIR(st.st_mode)) {
        fprintf(stderr, "[fg-vmm] invalid --volume host path '%s' (not a directory)\n", host);
        exit(125);
    }
}

static void check_result(KrunResult result, const char *what) {
    if (result != KRUN_RESULT_SUCCESS) {
        const char *name = krun_result_name_cstr(result);
        fprintf(stderr, "[fg-vmm] %s failed: %s (%llu)\n",
                what, name ? name : "?", (unsigned long long) result);
        exit(125);
    }
}

static void check_handle(void *handle, const char *what) {
    if (handle == NULL) {
        fprintf(stderr, "[fg-vmm] %s failed\n", what);
        exit(125);
    }
}

static void write_single_line_map(uid_t uid, gid_t gid) {
    const char *failed = NULL;
    int rc = fg_write_single_line_map_at("/proc/self", uid, gid, &failed);
    if (rc != 0) {
        fprintf(stderr, "[fg-vmm] write /proc/self/%s: %s\n",
                failed != NULL ? failed : "map", strerror(-rc));
        exit(125);
    }
}

static int uid_map_state(void) {
    char buf[8];
    int fd = open("/proc/self/uid_map", O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return -errno;
    }
    ssize_t n;
    do {
        n = read(fd, buf, sizeof(buf));
    } while (n < 0 && errno == EINTR);
    int saved = errno;
    if (close(fd) != 0 && n >= 0) {
        return -errno;
    }
    if (n < 0) {
        return -saved;
    }
    return n == 0 ? 1 : 0;
}

static int userns_helper_path(char *out, size_t len) {
    char exe[4096];
    ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    if (n < 0) {
        return -1;
    }
    exe[n] = '\0';
    char *slash = strrchr(exe, '/');
    if (slash == NULL) {
        return -1;
    }
    *slash = '\0';
    if (snprintf(out, len, "%s/fg_usermap", exe) >= (int) len) {
        return -1;
    }
    return 0;
}

/*
 * Maps a subuid/subgid range into the launcher's user namespace so the guest
 * can run as arbitrary uids (libkrun's virtiofs switches euid/egid per request).
 * An unprivileged process may only write a single-line uid_map; a range must be
 * written by a helper holding CAP_SETUID/CAP_SETGID in the parent namespace.
 *
 * Returns 0 when mapped, 1 when the helper is unavailable (namespace not yet
 * created), or the helper's exit status when it ran but failed.
 */
static int run_usermap_helper(void) {
    char helper[4096];
    if (userns_helper_path(helper, sizeof(helper)) != 0 || access(helper, X_OK) != 0) {
        return 1;
    }

    int p[2];
    if (pipe(p) != 0) {
        return 1;
    }
    signal(SIGPIPE, SIG_IGN);
    /* A cap'd launcher is non-dumpable, which makes its /proc/<pid>/uid_map
     * unopenable by the same-uid helper (the proc inode owner is the overflow
     * uid). Make it dumpable for the helper's brief run so it can open the map,
     * then restore the hardened default. Also clear ambient caps so the helper
     * does not inherit the launcher's cap_net_admin. */
    prctl(PR_SET_DUMPABLE, 1, 0, 0, 0);
    prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_CLEAR_ALL, 0, 0, 0);
    pid_t me = getpid();
    pid_t h = fork();
    if (h < 0) {
        close(p[0]);
        close(p[1]);
        return 1;
    }
    if (h == 0) {
        close(p[1]);
        char pidstr[16], fdstr[16];
        snprintf(pidstr, sizeof(pidstr), "%d", me);
        snprintf(fdstr, sizeof(fdstr), "%d", p[0]);
        execl(helper, "fg_usermap", pidstr, fdstr, (char *) NULL);
        _exit(127);
    }
    close(p[0]);

    if (unshare(CLONE_NEWUSER | CLONE_NEWNS) != 0) {
        fprintf(stderr, "[fg-vmm] unshare(user+mount): %s\n", strerror(errno));
        close(p[1]);
        waitpid(h, NULL, 0);
        exit(125);
    }
    char c = 'x';
    (void) write(p[1], &c, 1);
    close(p[1]);

    int st;
    waitpid(h, &st, 0);
    if (WIFEXITED(st)) {
        return WEXITSTATUS(st);
    }
    return 255;
}

/* Enters a private mount namespace (plus a user namespace when unprivileged)
 * for every VM so virtiofs guest credentials and volume bind mounts are
 * isolated from the host. Must run while the process is still single-threaded:
 * unshare(CLONE_NEWUSER) is rejected once other threads exist, so this is
 * called before the log-ring thread starts. */
static void setup_namespaces(void) {
    uid_t uid = getuid();
    gid_t gid = getgid();
    if (geteuid() == 0) {
        if (unshare(CLONE_NEWNS) != 0) {
            fprintf(stderr, "[fg-vmm] unshare(CLONE_NEWNS): %s\n", strerror(errno));
            exit(125);
        }
    } else {
        int r = run_usermap_helper();
        if (r != 0) {
            if (r == 1) {
                fprintf(stderr,
                        "[fg-vmm] WARNING: fg_usermap unavailable; using a single-uid mapping. "
                        "Images that chown to non-root uids will fail; install fg_usermap and "
                        "add a range in /etc/subuid and /etc/subgid.\n");
                if (unshare(CLONE_NEWUSER | CLONE_NEWNS) != 0) {
                    fprintf(stderr, "[fg-vmm] unshare(user+mount): %s\n", strerror(errno));
                    exit(125);
                }
                write_single_line_map(uid, gid);
            } else if (r == FG_USERMAP_EXIT_NO_RANGE) {
                int state = uid_map_state();
                if (state < 0) {
                    fprintf(stderr, "[fg-vmm] read /proc/self/uid_map: %s\n", strerror(-state));
                    exit(125);
                }
                if (state == 0) {
                    fprintf(stderr,
                            "[fg-vmm] fg_usermap reported no range but uid_map is already populated\n");
                    exit(125);
                }
                fprintf(stderr,
                        "[fg-vmm] WARNING: no subuid/subgid range for uid %lu; using a single-uid "
                        "mapping. Images that chown to non-root uids will fail; add a range in "
                        "/etc/subuid and /etc/subgid.\n",
                        (unsigned long) uid);
                write_single_line_map(uid, gid);
            } else {
                fprintf(stderr,
                        "[fg-vmm] user namespace mapping failed (fg_usermap exit %d); check "
                        "/etc/subuid, /etc/subgid and fg_usermap permissions/capabilities.\n",
                        r);
                exit(125);
            }
        }
    }
    prctl(PR_SET_DUMPABLE, 0, 0, 0, 0);
    if (mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) != 0) {
        fprintf(stderr, "[fg-vmm] make / private: %s\n", strerror(errno));
        exit(125);
    }
}

static void setup_volume_mounts(void) {
    if (volume_count == 0) {
        return;
    }
    long root_fd = fg_root_open(rootfs_dir);
    if (root_fd < 0) {
        fprintf(stderr, "[fg-vmm] open rootfs %s: %s\n", rootfs_dir, strerror((int) -root_fd));
        exit(125);
    }
    for (int i = 0; i < volume_count; i++) {
        const volume_t *v = &volumes[i];
        char rel[4096];
        int n = snprintf(rel, sizeof(rel), "%s", v->guest[0] == '/' ? v->guest + 1 : v->guest);
        if (n < 0 || (size_t) n >= sizeof(rel) || rel[0] == '\0') {
            fprintf(stderr, "[fg-vmm] invalid volume guest path\n");
            exit(125);
        }
        int rc = fg_mkdir_in_root((int) root_fd, rel, 0755);
        if (rc != 0) {
            fprintf(stderr, "[fg-vmm] mkdir %s in rootfs: %s\n", rel, strerror(-rc));
            exit(125);
        }
        char *dest = fg_realpath_in_root((int) root_fd, rel);
        if (dest == NULL) {
            fprintf(stderr, "[fg-vmm] cannot resolve %s in rootfs\n", rel);
            exit(125);
        }
        if (mount(v->host, dest, NULL, MS_BIND | MS_REC, NULL) != 0) {
            fprintf(stderr, "[fg-vmm] bind %s -> %s: %s\n", v->host, dest, strerror(errno));
            exit(125);
        }
        if (v->read_only) {
            if (mount(NULL, dest, NULL, MS_BIND | MS_REMOUNT | MS_RDONLY, NULL) != 0) {
                fprintf(stderr, "[fg-vmm] remount ro %s: %s\n", dest, strerror(errno));
                exit(125);
            }
        }
        fprintf(stderr, "[fg-vmm] volume %s -> %s%s\n", v->host, dest, v->read_only ? " (ro)" : "");
        free(dest);
    }
    close((int) root_fd);
}

static void check_workdir(void) {
    long root_fd = fg_root_open(rootfs_dir);
    if (root_fd < 0) {
        fprintf(stderr, "[fg-vmm] open rootfs %s: %s\n", rootfs_dir, strerror((int) -root_fd));
        exit(125);
    }
    char rel[4096];
    int n = snprintf(rel, sizeof(rel), "%s", workdir[0] == '/' ? workdir + 1 : workdir);
    if (n < 0 || (size_t) n >= sizeof(rel)) {
        fprintf(stderr, "[fg-vmm] working directory path too long\n");
        exit(125);
    }
    int fd = fg_open_in_root((int) root_fd, rel[0] ? rel : ".", O_PATH | O_DIRECTORY, 0);
    close((int) root_fd);
    if (fd < 0) {
        fprintf(stderr,
                "[fg-vmm] working directory '%s' does not exist in the guest rootfs; "
                "create it in the image or mount it as a volume\n", workdir);
        exit(125);
    }
    close(fd);
}

/* ----- bounded console log ring -------------------------------------- */
/* Keeps the last N console lines in memory and periodically rewrites
 * vm.log atomically, so the file never grows without bound. */

#define LOG_LINE_MAX 8192

static int log_read_fd = -1;
static char **log_ring;
static int log_ring_count;
static int log_dirty;
static int log_new;
static char log_pending[LOG_LINE_MAX];
static size_t log_pending_len;
static pthread_mutex_t log_mtx = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t log_read_mtx = PTHREAD_MUTEX_INITIALIZER;

static void log_ring_add(const char *s, size_t len) {
    char *copy = malloc(len + 1);
    if (copy == NULL) {
        return;
    }
    memcpy(copy, s, len);
    copy[len] = '\0';
    pthread_mutex_lock(&log_mtx);
    if (log_ring_count == log_lines) {
        free(log_ring[0]);
        memmove(log_ring, log_ring + 1, (size_t) (log_lines - 1) * sizeof(char *));
        log_ring_count--;
    }
    log_ring[log_ring_count++] = copy;
    log_dirty = 1;
    log_new++;
    pthread_mutex_unlock(&log_mtx);
}

static void log_flush(void) {
    pthread_mutex_lock(&log_mtx);
    if (!log_dirty) {
        pthread_mutex_unlock(&log_mtx);
        return;
    }
    char tmp[4096];
    snprintf(tmp, sizeof(tmp), "%s.tmp", log_file);
    FILE *f = fopen(tmp, "w");
    if (f != NULL) {
        for (int i = 0; i < log_ring_count; i++) {
            fputs(log_ring[i], f);
            fputc('\n', f);
        }
        fclose(f);
        rename(tmp, log_file);
    }
    log_dirty = 0;
    log_new = 0;
    pthread_mutex_unlock(&log_mtx);
}

/* Splits a chunk into lines, appending completed lines to the ring. Caller
 * must hold log_read_mtx. */
static void log_feed(const char *buf, size_t n) {
    for (size_t i = 0; i < n; i++) {
        char c = buf[i];
        if (c == '\n') {
            log_ring_add(log_pending, log_pending_len);
            log_pending_len = 0;
        } else if (log_pending_len < sizeof(log_pending) - 1) {
            log_pending[log_pending_len++] = c;
        }
    }
}

/* Drains whatever is still buffered in the console pipe and flushes the ring.
 * Runs from the interposed _exit() hook, since libkrun terminates the process
 * with _exit() and never flushes on its own. */
static void log_final_flush(void) {
    if (log_file == NULL || log_read_fd < 0) {
        return;
    }
    char buf[4096];
    pthread_mutex_lock(&log_read_mtx);
    for (;;) {
        ssize_t n = read(log_read_fd, buf, sizeof(buf));
        if (n > 0) {
            log_feed(buf, (size_t) n);
        } else if (n < 0 && (errno == EAGAIN || errno == EINTR)) {
            break;
        } else {
            break; /* EOF or error */
        }
    }
    if (log_pending_len > 0) {
        log_ring_add(log_pending, log_pending_len);
        log_pending_len = 0;
    }
    log_flush();
    pthread_mutex_unlock(&log_read_mtx);
}

static void *log_thread(void *arg) {
    (void) arg;
    char buf[4096];
    struct pollfd pfd;
    pfd.fd = log_read_fd;
    pfd.events = POLLIN;
    for (;;) {
        pfd.revents = 0;
        int pr = poll(&pfd, 1, 500);
        if (pr > 0 && (pfd.revents & (POLLIN | POLLHUP))) {
            pthread_mutex_lock(&log_read_mtx);
            ssize_t n = read(log_read_fd, buf, sizeof(buf));
            if (n > 0) {
                log_feed(buf, (size_t) n);
            } else if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) {
                if (log_pending_len > 0) {
                    log_ring_add(log_pending, log_pending_len);
                    log_pending_len = 0;
                }
                log_flush();
                pthread_mutex_unlock(&log_read_mtx);
                break;
            }
            pthread_mutex_unlock(&log_read_mtx);
            if (log_new >= 64) {
                log_flush();
            }
        } else {
            log_flush();
        }
    }
    return NULL;
}

static void setup_log_ring(const char *path, int max_lines) {
    if (path == NULL) {
        return;
    }
    log_file = strdup(path);
    log_lines = max_lines > 0 ? max_lines : FG_LOG_LINES_DEFAULT;
    log_ring = calloc((size_t) log_lines, sizeof(char *));
    if (log_file == NULL || log_ring == NULL) {
        return;
    }
    int p[2];
    if (pipe(p) != 0) {
        perror("pipe");
        return;
    }
    log_read_fd = p[0];
    int flags = fcntl(log_read_fd, F_GETFL, 0);
    if (flags >= 0) {
        fcntl(log_read_fd, F_SETFL, flags | O_NONBLOCK);
    }
    dup2(p[1], STDOUT_FILENO);
    dup2(p[1], STDERR_FILENO);
    if (p[1] > STDERR_FILENO) {
        close(p[1]);
    }
    setvbuf(stdout, NULL, _IONBF, 0);
    setvbuf(stderr, NULL, _IONBF, 0);
    pthread_t t;
    if (pthread_create(&t, NULL, log_thread, NULL) == 0) {
        pthread_detach(t);
    }
}

/* libkrun terminates the process with libc::_exit() (see vmm/mod.rs), which
 * bypasses atexit handlers and destructors. Interpose it from the executable
 * (linked with -rdynamic) so we can flush the bounded log ring one last time
 * before the process is torn down. */
__attribute__((noreturn)) void _exit(int status) {
    log_final_flush();
    syscall(SYS_exit_group, status);
    __builtin_unreachable();
}

static int parse_mac(const char *s, unsigned char *out) {
    return sscanf(s, "%hhx:%hhx:%hhx:%hhx:%hhx:%hhx",
                  &out[0], &out[1], &out[2], &out[3], &out[4], &out[5]) == 6;
}

/*
 * Privileged TAP lifecycle utilities (require CAP_NET_ADMIN).
 * The hypervisor owns this in production; dev/test uses these modes via
 * ff-jni/setup-caps.sh.
 */
static void run_tap_utility(void) {
    if (tap_name == NULL) {
        die("--tap-up/--tap-down require --tap NAME");
    }
    if (tap_up) {
        int rc = delete_tap_device(tap_name);
        if (rc != 0) {
            fprintf(stderr, "[fg-vmm] unable to clear stale tap %s: %s\n", tap_name, strerror(-rc));
            exit(125);
        }
        rc = create_tap_device(tap_name);
        if (rc < 0) {
            fprintf(stderr, "[fg-vmm] unable to create tap %s: %s\n", tap_name, strerror(-rc));
            exit(125);
        }
        if (bridge_name != NULL) {
            rc = attach_tap_to_bridge(tap_name, bridge_name);
            if (rc != 0) {
                fprintf(stderr, "[fg-vmm] unable to attach %s to %s: %d\n", tap_name, bridge_name, rc);
                int cleanup = delete_tap_device(tap_name);
                if (cleanup != 0) {
                    fprintf(stderr, "[fg-vmm] unable to clean up tap %s after attach failure: %s\n",
                            tap_name, strerror(-cleanup));
                }
                exit(125);
            }
        }
        fprintf(stderr, "[fg-vmm] tap %s up%s%s\n", tap_name,
                bridge_name ? " on " : "", bridge_name ? bridge_name : "");
    } else {
        int rc = delete_tap_device(tap_name);
        if (rc != 0) {
            fprintf(stderr, "[fg-vmm] unable to delete tap %s: %s\n", tap_name, strerror(-rc));
            exit(125);
        }
        fprintf(stderr, "[fg-vmm] tap %s down\n", tap_name);
    }
}

static void parse_args(int argc, char **argv) {
    int i = 1;
    for (; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "--") == 0) {
            i++;
            break;
        } else if (strcmp(a, "--rootfs") == 0 && i + 1 < argc) {
            rootfs_dir = argv[++i];
        } else if (strcmp(a, "--tag") == 0 && i + 1 < argc) {
            rootfs_tag = argv[++i];
        } else if (strcmp(a, "--vcpus") == 0 && i + 1 < argc) {
            vcpus = parse_int_range("--vcpus", argv[++i], FG_VCPUS_MIN, FG_VCPUS_MAX);
        } else if (strcmp(a, "--ram") == 0 && i + 1 < argc) {
            ram_mib = parse_int_range("--ram", argv[++i], FG_RAM_MIB_MIN, FG_RAM_MIB_MAX);
        } else if (strcmp(a, "--workdir") == 0 && i + 1 < argc) {
            workdir = argv[++i];
            require_guest_path("--workdir", workdir);
        } else if (strcmp(a, "--tap") == 0 && i + 1 < argc) {
            tap_name = argv[++i];
        } else if (strcmp(a, "--vm-id") == 0 && i + 1 < argc) {
            vm_id_arg = argv[++i];
        } else if (strcmp(a, "--bridge") == 0 && i + 1 < argc) {
            bridge_name = argv[++i];
        } else if (strcmp(a, "--mac") == 0 && i + 1 < argc) {
            if (!parse_mac(argv[++i], guest_mac)) {
                die("invalid --mac (expected aa:bb:cc:dd:ee:ff)");
            }
            mac_set = 1;
        } else if (strcmp(a, "--tap-up") == 0) {
            tap_up = 1;
        } else if (strcmp(a, "--tap-down") == 0) {
            tap_down = 1;
        } else if (strcmp(a, "--rm-tree") == 0 && i + 1 < argc) {
            rm_tree_path = argv[++i];
        } else if (strcmp(a, "--no-dhcp") == 0) {
            dhcp_enabled = 0;
        } else if (strcmp(a, "--foreground") == 0) {
            foreground = 1;
        } else if (strcmp(a, "--log-file") == 0 && i + 1 < argc) {
            log_file = argv[++i];
        } else if (strcmp(a, "--log-lines") == 0 && i + 1 < argc) {
            log_lines = parse_int_range("--log-lines", argv[++i], 1, FG_LOG_LINES_MAX);
        } else if (strcmp(a, "--env") == 0 && i + 1 < argc) {
            if (env_count >= MAX_ITEMS) die("too many env vars");
            envs[env_count++] = argv[++i];
        } else if (strcmp(a, "--volume") == 0 && i + 1 < argc) {
            if (volume_count >= MAX_ITEMS) die("too many volumes");
            char *spec = argv[++i];
            char *host = spec;
            char *guest = strchr(spec, ':');
            if (guest == NULL) {
                die("invalid --volume (expected HOST:GUEST[:ro])");
            }
            *guest++ = '\0';
            char *ro = strchr(guest, ':');
            int read_only = 0;
            if (ro != NULL) {
                *ro++ = '\0';
                if (strchr(ro, ':') != NULL || strcmp(ro, "ro") != 0) {
                    die("invalid --volume mode (only 'ro' is supported)");
                }
                read_only = 1;
            }
            require_volume_host(host);
            require_volume_guest(guest);
            volumes[volume_count].host = host;
            volumes[volume_count].guest = guest;
            volumes[volume_count].read_only = read_only;
            volume_count++;
        } else {
            fprintf(stderr, "[fg-vmm] unknown option: %s\n", a);
            exit(125);
        }
    }
    for (; i < argc; i++) {
        if (command_count >= MAX_ITEMS) die("too many command args");
        command[command_count++] = argv[i];
    }
    if (tap_up || tap_down || rm_tree_path != NULL) {
        return;
    }
    if (rootfs_dir == NULL) {
        die("--rootfs is required");
    }
    if (command_count == 0) {
        command[command_count++] = "/bin/sh";
    }
}

/*
 * Detach the launcher from any controlling terminal / parent process tree.
 *
 * This runs in main() while the process is still single-threaded, so a raw
 * fork() is safe here. It intentionally does NOT happen in the host JVM: a
 * fork() in a multithreaded process may only be followed by async-signal-safe
 * calls before exec(), and forking a running JVM (JIT/GC/JVMCI) can corrupt
 * JVM-internal state and crash unrelated threads. The JVM therefore spawns
 * this binary with posix_spawn and never forks itself.
 *
 * Double fork reparents the launcher to init/subreaper so it leaves the host's
 * descendant tree and survives the hypervisor restarting. No pid is reported;
 * discovery is /proc/<pid>/comm (the process name is set to the VM id).
 */
static void daemonize(void) {
    pid_t mid = fork();
    if (mid < 0) {
        die("fork failed");
    }
    if (mid > 0) {
        _exit(0);
    }
    if (setsid() == -1) {
        _exit(125);
    }
    pid_t child = fork();
    if (child < 0) {
        _exit(125);
    }
    if (child > 0) {
        _exit(0);
    }
}

/*
 * TAPs are persistent and the launcher cannot clean up after itself: libkrun
 * _exit()s the process on guest exit, so no atexit handler runs. This watcher
 * is forked before setup_namespaces() (so it keeps host-netns CAP_NET_ADMIN)
 * and holds the read end of a pipe whose write end stays open in the launcher;
 * when the launcher dies for any reason the pipe hits EOF and the watcher
 * deletes exactly the TAP it was started with (by ifindex, so a recreated TAP
 * for a restarted VM is never touched).
 */
static void spawn_tap_watcher(int ifindex) {
    int p[2];
    if (pipe(p) != 0) {
        return;
    }
    pid_t w = fork();
    if (w < 0) {
        close(p[0]);
        close(p[1]);
        return;
    }
    if (w == 0) {
        close(p[1]);
        if (vm_id_arg != NULL) {
            char comm[16];
            snprintf(comm, sizeof(comm), "%s-watch", vm_id_arg);
            prctl(PR_SET_NAME, (unsigned long) comm, 0, 0, 0);
        }
        char buf[1];
        while (read(p[0], buf, 1) > 0) {
        }
        close(p[0]);
        delete_tap_device_index(ifindex);
        _exit(0);
    }
    close(p[0]);
}

int main(int argc, char **argv) {
    parse_args(argc, argv);

    if (tap_up || tap_down) {
        run_tap_utility();
        return 0;
    }

    if (rm_tree_path != NULL) {
        setup_namespaces();
        int rc = fg_rmtree(rm_tree_path);
        if (rc != 0) {
            fprintf(stderr, "[fg-vmm] rm-tree %s: %s\n", rm_tree_path, strerror(-rc));
            return 125;
        }
        return 0;
    }

    if (!foreground) {
        daemonize();
    }

    if (tap_name != NULL) {
        int idx = tap_ifindex(tap_name);
        if (idx > 0) {
            spawn_tap_watcher(idx);
        }
    }

    setup_namespaces();

    setup_log_ring(log_file, log_lines);

    const char *vm_id = vm_id_arg;
    if (vm_id != NULL) {
        char comm[16];
        snprintf(comm, sizeof(comm), "%s", vm_id);
        prctl(PR_SET_NAME, (unsigned long) comm, 0, 0, 0);
    }
    fprintf(stderr, "[fg-vmm] starting vm=%s rootfs=%s vcpus=%d ram=%d\n",
            vm_id ? vm_id : "-", rootfs_dir, vcpus, ram_mib);

    if (!mac_set) {
        guest_mac[0] = FG_MAC_PREFIX_0;
        guest_mac[1] = FG_MAC_PREFIX_1;
        guest_mac[2] = FG_MAC_PREFIX_2;
        unsigned v = (unsigned) getpid();
        guest_mac[3] = (v >> 16) & 0xff;
        guest_mac[4] = (v >> 8) & 0xff;
        guest_mac[5] = v & 0xff;
        mac_set = 1;
    }

    KrunError krun_err = NULL;

    check_result(krun_init_log(1, KRUN_LOG_LEVEL_WARN, KRUN_LOG_STYLE_NEVER, 0, &krun_err),
                 "krun_init_log");

    setup_volume_mounts();
    check_workdir();

    struct rlimit rlim;
    if (getrlimit(RLIMIT_NOFILE, &rlim) == 0) {
        rlim.rlim_cur = rlim.rlim_max;
        setrlimit(RLIMIT_NOFILE, &rlim);
    }

    KrunPayload payload = krun_payload_load_krunfw(&krun_err);
    check_handle(payload, "krun_payload_load_krunfw");

    KrunFsOverlay overlay = krun_fs_overlay_new();
    check_handle(overlay, "krun_fs_overlay_new");

    KrunInitBuilder init_builder = krun_init_config_builder();
    check_handle(init_builder, "krun_init_config_builder");
    for (int i = 0; i < command_count; i++) {
        krun_init_builder_arg(init_builder, KRUN_STR(command[i]));
    }
    for (int i = 0; i < env_count; i++) {
        krun_init_builder_env_var(init_builder, KRUN_STR(envs[i]));
    }
    krun_init_builder_workdir(init_builder, KRUN_PATH(workdir));
    if (tap_name != NULL && dhcp_enabled) {
        krun_init_builder_dhcp(init_builder, true);
        krun_init_builder_dhcp_renew(init_builder, true);
    }
    KrunInitConfig init_config = krun_init_builder_build(init_builder);
    check_handle(init_config, "krun_init_builder_build");
    check_result(krun_init_config_apply(init_config, overlay, payload, &krun_err),
                 "krun_init_config_apply");

    KrunMmioDeviceManager devices = krun_mmio_device_manager_new();
    check_handle(devices, "krun_mmio_device_manager_new");

    KrunConsoleBuilder console_builder = krun_console_device_builder();
    check_handle(console_builder, "krun_console_device_builder");
    check_result(krun_console_builder_add_default_console(console_builder, 0, 1, 2, &krun_err),
                 "krun_console_builder_add_default_console");
    KrunConsoleDevice console = krun_console_builder_build(console_builder, &krun_err);
    check_handle(console, "krun_console_builder_build");
    krun_mmio_device_manager_add(devices, console);

    KrunFsDevice rootfs = krun_fs_device_new(KRUN_STR(rootfs_tag), KRUN_PATH(rootfs_dir), &krun_err);
    check_handle(rootfs, "krun_fs_device_new");
    krun_fs_device_set_overlay(rootfs, overlay);
    krun_mmio_device_manager_add(devices, rootfs);

    KrunRngDevice rng = krun_rng_device_new(&krun_err);
    if (rng != NULL) {
        krun_mmio_device_manager_add(devices, rng);
    }

    if (tap_name != NULL) {
        KrunNetDevice net = krun_net_device_new_tap(
            KRUN_STR("net0"), KRUN_STR(tap_name), guest_mac,
            FG_COMPAT_NET_FEATURES, &krun_err);
        check_handle(net, "krun_net_device_new_tap");
        krun_mmio_device_manager_add(devices, net);
        fprintf(stderr, "[fg-vmm] net0 -> tap %s (dhcp=%d)\n", tap_name, dhcp_enabled);
    }

    KrunVmmBuilder vmm_builder = krun_vmm_builder_new();
    check_handle(vmm_builder, "krun_vmm_builder_new");
    check_result(krun_vmm_builder_vcpus(vmm_builder, (uint8_t) vcpus, &krun_err),
                 "krun_vmm_builder_vcpus");
    check_result(krun_vmm_builder_ram_mib(vmm_builder, (uint32_t) ram_mib, &krun_err),
                 "krun_vmm_builder_ram_mib");
    krun_vmm_builder_payload(vmm_builder, payload);
    krun_vmm_builder_devices(vmm_builder, devices);

    KrunVmm vmm = krun_vmm_builder_build(vmm_builder, &krun_err);
    check_handle(vmm, "krun_vmm_builder_build");

    /* Never returns on success: libkrun _exit()s this process when the guest exits. */
    KrunResult run_result = krun_vmm_run_and_exit(vmm, &krun_err);
    check_result(run_result, "krun_vmm_run_and_exit");
    return 0;
}
