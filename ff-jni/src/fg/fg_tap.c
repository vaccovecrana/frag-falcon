#define _GNU_SOURCE
#include "fg_tap.h"

#include <dirent.h>
#include <fcntl.h>
#include <poll.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>
#include <stdio.h>
#include <errno.h>

#include <arpa/inet.h>
#include <net/if.h>
#include <linux/if_arp.h>
#include <linux/if_bridge.h>
#include <linux/if_tun.h>
#include <linux/rtnetlink.h>
#include <sys/ioctl.h>
#include <sys/socket.h>

#define SIOCBRADDIF	0x89a2
#define FG_TAP_DELETE_TIMEOUT_MS 2000
#define FG_TAP_GONE_TIMEOUT_MS 2000
#define FG_TAP_GONE_POLL_MS 20

static long monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000L + ts.tv_nsec / 1000000L;
}

static int valid_if_name(const char *name) {
    return name != NULL && name[0] != '\0' && strlen(name) < IFNAMSIZ;
}

static int fail_tap(int fd, int sock, const char *if_name, int err) {
    if (sock >= 0) {
        close(sock);
    }
    if (fd >= 0) {
        close(fd);
    }
    delete_tap_device(if_name);
    return -err;
}

int create_tap_device(const char *if_name) {
    struct ifreq ifr;
    int sock = -1;
    int err;
    int saved;

    if (!valid_if_name(if_name)) {
        return -EINVAL;
    }
    int fd = open("/dev/net/tun", O_RDWR);
    if (fd < 0) {
        saved = errno;
        perror("Failed to open /dev/net/tun");
        return -saved;
    }

    memset(&ifr, 0, sizeof(ifr));
    ifr.ifr_flags = IFF_TAP | IFF_NO_PI;
    strncpy(ifr.ifr_name, if_name, IFNAMSIZ - 1);
    ifr.ifr_name[IFNAMSIZ - 1] = '\0';

    err = ioctl(fd, TUNSETIFF, &ifr);
    if (err < 0) {
        saved = errno;
        perror("Failed to set TUNSETIFF");
        close(fd);
        return -saved;
    }

    err = ioctl(fd, TUNSETPERSIST, 1);
    if (err < 0) {
        saved = errno;
        perror("Failed to set TUNSETPERSIST");
        close(fd);
        return -saved;
    }

    err = ioctl(fd, TUNSETOWNER, (unsigned long) getuid());
    if (err < 0) {
        saved = errno;
        perror("Failed to set TUNSETOWNER");
        return fail_tap(fd, sock, if_name, saved);
    }

    sock = socket(AF_INET, SOCK_DGRAM, 0);
    if (sock < 0) {
        saved = errno;
        perror("Failed to open control socket");
        return fail_tap(fd, sock, if_name, saved);
    }

    memset(&ifr, 0, sizeof(ifr));
    strncpy(ifr.ifr_name, if_name, IFNAMSIZ - 1);
    ifr.ifr_name[IFNAMSIZ - 1] = '\0';

    err = ioctl(sock, SIOCGIFFLAGS, &ifr);
    if (err < 0) {
        saved = errno;
        perror("Failed to get interface flags");
        return fail_tap(fd, sock, if_name, saved);
    }

    ifr.ifr_flags |= IFF_UP | IFF_RUNNING;

    err = ioctl(sock, SIOCSIFFLAGS, &ifr);
    if (err < 0) {
        saved = errno;
        perror("Failed to set interface flags");
        return fail_tap(fd, sock, if_name, saved);
    }

    close(sock);
    close(fd);

    return 0;
}

struct nl_req {
    struct nlmsghdr nlh;
    struct ifinfomsg ifi;
    char buffer[1024];
};

int tap_ifindex(const char *if_name) {
    return (int) if_nametoindex(if_name);
}

int delete_tap_device_index(int ifindex) {
    if (ifindex <= 0) {
        return 0;
    }
    int fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
    if (fd < 0) {
        return -errno;
    }

    struct sockaddr_nl local;
    memset(&local, 0, sizeof(local));
    local.nl_family = AF_NETLINK;
    if (bind(fd, (struct sockaddr *) &local, sizeof(local)) < 0) {
        int saved = errno;
        close(fd);
        return -saved;
    }

    struct nl_req req;
    memset(&req, 0, sizeof(req));
    req.nlh.nlmsg_len = NLMSG_LENGTH(sizeof(struct ifinfomsg));
    req.nlh.nlmsg_type = RTM_DELLINK;
    req.nlh.nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;
    req.nlh.nlmsg_seq = 1;
    req.ifi.ifi_family = AF_UNSPEC;
    req.ifi.ifi_index = ifindex;

    struct sockaddr_nl addr;
    memset(&addr, 0, sizeof(addr));
    addr.nl_family = AF_NETLINK;
    struct iovec iov = {
        .iov_base = &req,
        .iov_len = req.nlh.nlmsg_len
    };
    struct msghdr msg = {
        .msg_name = &addr,
        .msg_namelen = sizeof(addr),
        .msg_iov = &iov,
        .msg_iovlen = 1
    };

    if (sendmsg(fd, &msg, 0) < 0) {
        int saved = errno;
        close(fd);
        return -saved;
    }

    int result = 0;
    long deadline = monotonic_ms() + FG_TAP_DELETE_TIMEOUT_MS;
    char buf[4096];
    for (;;) {
        long remaining = deadline - monotonic_ms();
        if (remaining <= 0) {
            result = -ETIMEDOUT;
            break;
        }
        struct pollfd pfd = {.fd = fd, .events = POLLIN};
        int pr = poll(&pfd, 1, (int) remaining);
        if (pr < 0) {
            if (errno == EINTR) {
                continue;
            }
            result = -errno;
            break;
        }
        if (pr == 0) {
            result = -ETIMEDOUT;
            break;
        }
        struct sockaddr_nl from;
        struct iovec riov = {
            .iov_base = buf,
            .iov_len = sizeof(buf)
        };
        struct msghdr rmsg = {
            .msg_name = &from,
            .msg_namelen = sizeof(from),
            .msg_iov = &riov,
            .msg_iovlen = 1
        };
        ssize_t n = recvmsg(fd, &rmsg, 0);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            result = -errno;
            break;
        }
        int done = 0;
        int len = (int) n;
        for (struct nlmsghdr *nh = (struct nlmsghdr *) buf;
             NLMSG_OK(nh, len);
             nh = NLMSG_NEXT(nh, len)) {
            if (nh->nlmsg_seq != 1) {
                continue;
            }
            if (nh->nlmsg_type == NLMSG_ERROR) {
                struct nlmsgerr *err = (struct nlmsgerr *) NLMSG_DATA(nh);
                if (err->error == 0 || err->error == -ENODEV || err->error == -ENOENT) {
                    result = 0;
                } else {
                    result = err->error < 0 ? err->error : -err->error;
                }
                done = 1;
                break;
            }
            if (nh->nlmsg_type == NLMSG_DONE) {
                result = 0;
                done = 1;
                break;
            }
        }
        if (done) {
            break;
        }
    }
    close(fd);
    return result;
}

int delete_tap_device(const char *if_name) {
    if (!valid_if_name(if_name)) {
        return -EINVAL;
    }
    int ifindex = tap_ifindex(if_name);
    if (ifindex <= 0) {
        return 0;
    }
    int rc = delete_tap_device_index(ifindex);
    if (rc != 0) {
        return rc;
    }
    long deadline = monotonic_ms() + FG_TAP_GONE_TIMEOUT_MS;
    while (if_nametoindex(if_name) != 0) {
        if (monotonic_ms() >= deadline) {
            return -ETIMEDOUT;
        }
        struct timespec ts = {
            .tv_sec = 0,
            .tv_nsec = FG_TAP_GONE_POLL_MS * 1000000L
        };
        nanosleep(&ts, NULL);
    }
    return 0;
}

int is_tap_attached_to_bridge(const char *if_name, const char *br_name) {
    char path[256];
    struct dirent *entry;
    DIR *dp;
    if (!valid_if_name(if_name) || !valid_if_name(br_name)) {
        return -1;
    }
    snprintf(path, sizeof(path), "/sys/class/net/%s/brif", br_name);
    dp = opendir(path);
    if (dp == NULL) {
        perror("opendir");
        return -1;
    }
    while ((entry = readdir(dp))) {
        if (strcmp(entry->d_name, if_name) == 0) {
            closedir(dp);
            return 1; // TAP interface is already attached to the bridge
        }
    }
    closedir(dp);
    return 0; // TAP interface is not attached to the bridge
}

int attach_tap_to_bridge(const char *if_name, const char *br_name) {
    int sockfd;
    struct ifreq ifr;

    if (!valid_if_name(if_name) || !valid_if_name(br_name)) {
        return -EINVAL;
    }
    sockfd = socket(AF_UNIX, SOCK_DGRAM, 0);
    if (sockfd < 0) {
        perror("Socket creation failed");
        return -1;
    }

    int attached = is_tap_attached_to_bridge(if_name, br_name);
    if (attached < 0) {
        close(sockfd);
        return -2;
    }
    if (attached == 1) {
        printf("TAP interface %s is already attached to bridge %s\n", if_name, br_name);
        close(sockfd);
        return 0;
    }

    memset(&ifr, 0, sizeof(ifr));
    strncpy(ifr.ifr_name, br_name, IFNAMSIZ - 1);
    if (ioctl(sockfd, SIOCGIFINDEX, &ifr) < 0) {
        perror("Getting bridge interface index failed");
        close(sockfd);
        return -3;
    }

    memset(&ifr, 0, sizeof(ifr));
    strncpy(ifr.ifr_name, if_name, IFNAMSIZ - 1);
    if (ioctl(sockfd, SIOCGIFINDEX, &ifr) < 0) {
        perror("Getting TAP interface index failed");
        close(sockfd);
        return -4;
    }
    int if_index = ifr.ifr_ifindex;

    memset(&ifr, 0, sizeof(ifr));
    strncpy(ifr.ifr_name, br_name, IFNAMSIZ - 1);
    ifr.ifr_ifindex = if_index;
    if (ioctl(sockfd, SIOCBRADDIF, &ifr) < 0) {
        perror("Adding interface to bridge failed");
        close(sockfd);
        return -5;
    }

    close(sockfd);
    return 0;
}

