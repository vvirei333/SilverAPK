/*
 * skernel — native Silver userspace bridge for SilverAPK.
 *
 * Loads an unmodified static Silver ELF into a dedicated low-VA region and
 * traps its Silver `svc #0` calls with a seccomp filter keyed on the
 * instruction pointer. Runtime code and Bionic live in high VA, so their
 * Linux syscalls are allowed by the same filter. This is the no-VM path for
 * running WerewolfOS/Silver userland inside an Android app.
 *
 * Milestone 1: console/lifecycle calls plus a host-backed SFS filesystem
 * rooted at SKERNEL_ROOT (default ./sfsroot). Guest "/" maps to that root,
 * with /sfs and /tmp created on startup.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/random.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <ucontext.h>
#include <elf.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <asm/siginfo.h>
#include <poll.h>

#include "net_bridge.h"
#include "host_drivers.h"

#ifndef SYS_SECCOMP
#define SYS_SECCOMP 1
#endif

#define SILVER_PAGE 4096ULL
#define SILVER_SYSCALL_ERROR (~0ULL)
#define SILVER_PATH_MAX 192

/* Silver native ABI numbers (os/userspace/src/syscall.rs). */
#define SYS_SLEEP 1
#define SYS_SEND 2
#define SYS_RECEIVE 3
#define SYS_REGISTER 4
#define SYS_LOOKUP 5
#define SYS_PRINT 6
#define SYS_WHOAMI 7
#define SYS_PRINT_HEX 8
#define SYS_PRINT_DEC 9
#define SYS_SPAWN 14
#define SYS_EXIT 15
#define SYS_UNREGISTER 16
#define SYS_TASK_ALIVE 17
#define SYS_READ 19
#define SYS_UPTIME 20
#define SYS_MEMINFO 21
#define SYS_TASK_LIST 22
#define SYS_SPAWN_ARGS 23
#define SYS_ARGS 24
#define SYS_WAIT 25
#define SYS_KILL 26
#define SYS_FS_OPEN 27
#define SYS_FS_READ 28
#define SYS_FS_WRITE 29
#define SYS_FS_CREATE 30
#define SYS_FS_CLOSE 31
#define SYS_FS_READ_DIR 32
#define SYS_FS_MKDIR 33
#define SYS_CHDIR 34
#define SYS_GETCWD 35
#define SYS_FS_UNLINK 36
#define SYS_FS_RMDIR 37
#define SYS_FS_RENAME 38
#define SYS_CONSOLE_SET 39
#define SYS_TASK_RESUME 40
#define SYS_WAIT_EVENT 41
#define SYS_CAP_GET_TASK_ID 60
#define SYS_CAP_GRANT 61
#define SYS_ALLOC_DMA 67
#define SYS_PCI_READ 68
#define SYS_PCI_WRITE 69
#define SYS_SPAWN_PATH 70
#define SYS_MEMINFO_V2 85
#define SYS_HEALTH 86
#define SYS_FS_REPLACE 87
#define SYS_FS_USAGE 88
#define SYS_SPAWN_LINUX_PATH 98
#define SYS_CAP_FIND 99
#define SYS_SPAWN_ARGS_CONSOLE 105
#define SYS_MAP_PHYS 62
#define SYS_MAP_PHYS_NC 96
#define SYS_RANDOM 90
#define SYS_DMA_GRANT_SELF 101
#define SYS_MMIO_GRANT 102
#define SYS_MMIO_CLAIM 103
#define SYS_PLATFORM_INFO 109
#define SYS_KLOG 110
#define SYS_UART_INFO 111
#define SYS_SPAWN_LINUX_ARGS 116
#define SYS_DRIVER_BOUND 104
#define SYS_HOST_DISPLAY_MAP 130
#define SYS_HOST_GPU_INFO 131
#define SYS_HOST_GPU_CLEAR 132
#define SYS_HOST_DRIVER_INFO 133

struct silver_dir_entry {
    uint8_t name[256];
    uint64_t name_len;
    uint64_t kind;
};

struct silver_fs_usage {
    uint64_t inodes;
    uint64_t data_blocks;
    uint64_t metadata_blocks;
    uint64_t blocks;
};

#define SILVER_GUEST_STACK_BASE 0x60000000ULL
#define SILVER_GUEST_STACK_SIZE (2ULL * 1024 * 1024)
#define IPC_MAX_TASKS 64
#define IPC_NAME_MAX 32
#define IPC_MAILBOX_DEPTH 16
#define IPC_SYSCALL_TIMEOUT (~1ULL)
#define IPC_SYSCALL_ERROR (~0ULL)

struct ipc_message {
    uint64_t sender;
    uint8_t payload[32];
};

struct ipc_task {
    uint64_t pid;
    uint64_t program;
    uint64_t argument;
    char name[IPC_NAME_MAX];
    uint32_t head;
    uint32_t tail;
    struct ipc_message mailbox[IPC_MAILBOX_DEPTH];
};

struct ipc_state {
    struct ipc_task tasks[IPC_MAX_TASKS];
};

static uint64_t start_ns;
static char guest_cwd[SILVER_PATH_MAX];
static char host_root[1024];
static char progs_dir[1024];
static char guest_args[256];
static uint64_t guest_map_lo = ~0ULL;
static uint64_t guest_map_hi = 0;
static pid_t child_pids[64];
static struct ipc_state *ipc_state;

static int load_guest(const char *path, uint64_t *entry_out, uint64_t *sp_out);

/* -------------------------------------------------------------------------
 * Emulated modern virtio-net PCI device + host network bridge.
 *
 * The app sandbox has no PCIe ECAM, DMA or TAP device.  libskernel provides
 * the Silver kernel's PCI/DMA/MMIO syscall surface from a shared low-VA
 * window and emulates one modern virtio-net function:
 *   - PCI config space and virtio capabilities (common/notify/device cfg)
 *   - BAR4 trap-and-emulate through PROT_NONE + SIGSEGV instruction decode
 *   - RX/TX virtqueue rings in process-shared DMA memory
 *   - a separate host-side bridge process translating Ethernet frames to
 *     ordinary unprivileged Android sockets (see net_bridge.h).
 * Guests (net_driver/net_server) stay unmodified native Silver ELFs.
 * ------------------------------------------------------------------------- */
#define SK_DMA_VA 0x50000000ULL
#define SK_DMA_SIZE (8ULL * 1024 * 1024)
#define SK_DMA_PHYS_BASE 0x30000000ULL
#define SK_BAR_VA 0x51000000ULL
#define SK_BAR_SIZE 0x10000ULL
#define SK_BAR_PHYS_BASE 0x10200000ULL
#define SK_BAR_PHYS (SK_BAR_PHYS_BASE + 4ULL * 0x10000ULL)
#define SK_CTRL_VA 0x52000000ULL
#define SK_CTRL_SIZE 0x20000ULL
#define SK_CTRL_MAGIC 0x534b4e45u
#define SK_VQ_SIZE 16

static const uint8_t SK_DEV_MAC[6] = {0x02, 0x53, 0x4c, 0x56, 0x45, 0x00};

struct sk_vq_cfg {
    uint64_t desc;
    uint64_t driver;
    uint64_t device;
    uint32_t enable;
    uint32_t pad;
};

struct sk_net_ctrl {
    uint32_t magic;
    uint32_t status;
    uint32_t dev_feat_sel;
    uint32_t drv_feat_sel;
    uint32_t driver_feature;
    uint32_t queue_select;
    struct sk_vq_cfg q[2];
    uint32_t dma_next;
    uint32_t pci_cmd;
    uint32_t pci_bar4;
    uint8_t pci_cfg[256];
};

static int sk_net_enabled;

static struct sk_net_ctrl *sk_ctrl(void) {
    return (struct sk_net_ctrl *)(uintptr_t)SK_CTRL_VA;
}

static uint8_t sk_le_byte(uint64_t v, unsigned index) {
    return (uint8_t)(v >> (8u * index));
}

static uint8_t sk_bar_read_byte(struct sk_net_ctrl *c, uint32_t off) {
    if (off < 0x1000) {
        if (off < 4) return sk_le_byte(c->dev_feat_sel, off);
        if (off < 8) {
            uint32_t features =
                c->dev_feat_sel == 0 ? 0x20u : (c->dev_feat_sel == 1 ? 0x1u : 0u);
            return sk_le_byte(features, off - 4);
        }
        if (off < 0x0C) return sk_le_byte(c->drv_feat_sel, off - 8);
        if (off < 0x10) return sk_le_byte(c->driver_feature, off - 0x0C);
        if (off == 0x12) return 2; /* num_queues */
        if (off == 0x14) return (uint8_t)(c->status & 0xFF);
        if (off == 0x15) return 0; /* config_generation */
        if (off == 0x16) return sk_le_byte(c->queue_select, 0);
        if (off == 0x17) return sk_le_byte(c->queue_select, 1);
        if (off == 0x18) return SK_VQ_SIZE;
        if (off == 0x19) return 0;
        if (off >= 0x1C && off < 0x1E)
            return sk_le_byte(c->q[c->queue_select & 1].enable, off - 0x1C);
        if (off >= 0x20 && off < 0x28)
            return sk_le_byte(c->q[c->queue_select & 1].desc, off - 0x20);
        if (off >= 0x28 && off < 0x30)
            return sk_le_byte(c->q[c->queue_select & 1].driver, off - 0x28);
        if (off >= 0x30 && off < 0x38)
            return sk_le_byte(c->q[c->queue_select & 1].device, off - 0x30);
        return 0;
    }
    if (off >= 0x3000 && off < 0x3010) {
        uint32_t rel = off - 0x3000;
        if (rel < 6) return SK_DEV_MAC[rel];
        if (rel < 8) return rel == 6 ? 1 : 0; /* VIRTIO_NET_S_LINK_UP */
        if (rel < 10) return rel == 8 ? 1 : 0; /* max_virtqueue_pairs */
        if (rel < 12) return sk_le_byte(1500, rel - 10); /* mtu */
        return 0;
    }
    return 0;
}

static uint64_t sk_bar_read(struct sk_net_ctrl *c, uint32_t off, unsigned size) {
    uint64_t value = 0;
    for (unsigned i = 0; i < size; i++) value |= (uint64_t)sk_bar_read_byte(c, off + i) << (8u * i);
    return value;
}

static void sk_bar_write(struct sk_net_ctrl *c, uint32_t off, uint64_t value, unsigned size) {
    if (off == 0x00 && size == 4) {
        __atomic_store_n(&c->dev_feat_sel, (uint32_t)value, __ATOMIC_RELEASE);
    } else if (off == 0x08 && size == 4) {
        __atomic_store_n(&c->drv_feat_sel, (uint32_t)value, __ATOMIC_RELEASE);
    } else if (off == 0x0C && size == 4) {
        __atomic_store_n(&c->driver_feature, (uint32_t)value, __ATOMIC_RELEASE);
    } else if (off == 0x14 && size == 1) {
        uint32_t status = (uint32_t)(value & 0xFF);
        __atomic_store_n(&c->status, status, __ATOMIC_RELEASE);
        if (status == 0) {
            __atomic_store_n(&c->q[0].enable, 0, __ATOMIC_RELEASE);
            __atomic_store_n(&c->q[1].enable, 0, __ATOMIC_RELEASE);
        }
    } else if (off == 0x16 && size == 2) {
        __atomic_store_n(&c->queue_select, (uint32_t)(value & 1), __ATOMIC_RELEASE);
    } else if (off == 0x1C && size == 2) {
        uint32_t sel = __atomic_load_n(&c->queue_select, __ATOMIC_RELAXED) & 1;
        __atomic_store_n(&c->q[sel].enable, (uint32_t)(value & 1), __ATOMIC_RELEASE);
    } else if (off == 0x20 && size == 8) {
        uint32_t sel = __atomic_load_n(&c->queue_select, __ATOMIC_RELAXED) & 1;
        __atomic_store_n(&c->q[sel].desc, value, __ATOMIC_RELEASE);
    } else if (off == 0x28 && size == 8) {
        uint32_t sel = __atomic_load_n(&c->queue_select, __ATOMIC_RELAXED) & 1;
        __atomic_store_n(&c->q[sel].driver, value, __ATOMIC_RELEASE);
    } else if (off == 0x30 && size == 8) {
        uint32_t sel = __atomic_load_n(&c->queue_select, __ATOMIC_RELAXED) & 1;
        __atomic_store_n(&c->q[sel].device, value, __ATOMIC_RELEASE);
    }
}

static int sk_shared_setup(void) {
    void *dma = mmap((void *)(uintptr_t)SK_DMA_VA, SK_DMA_SIZE, PROT_READ | PROT_WRITE,
                     MAP_SHARED | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
    if (dma == MAP_FAILED) return -1;
    void *bar = mmap((void *)(uintptr_t)SK_BAR_VA, SK_BAR_SIZE, PROT_NONE,
                     MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
    if (bar == MAP_FAILED) return -1;
    void *ctrl_mem = mmap((void *)(uintptr_t)SK_CTRL_VA, SK_CTRL_SIZE, PROT_READ | PROT_WRITE,
                          MAP_SHARED | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
    if (ctrl_mem == MAP_FAILED) return -1;
    memset(ctrl_mem, 0, SK_CTRL_SIZE);
    struct sk_net_ctrl *c = sk_ctrl();
    c->magic = SK_CTRL_MAGIC;
    uint8_t *p = c->pci_cfg;
    p[0] = 0xF4; p[1] = 0x1A; p[2] = 0x41; p[3] = 0x10; /* 1af4:1041 */
    p[0x04] = 0; p[0x05] = 0; p[0x06] = 0x10; p[0x07] = 0; /* status: cap list */
    p[0x08] = 0x01; p[0x09] = 0x00; p[0x0A] = 0x00; p[0x0B] = 0x02; /* Ethernet */
    p[0x34] = 0x40; /* capability list pointer */
    /* Common cfg capability at 0x40 (len 16): BAR4 offset 0x0000. */
    p[0x40] = 0x09; p[0x41] = 0x50; p[0x42] = 16; p[0x43] = 1; p[0x44] = 4;
    p[0x48] = 0x00; p[0x49] = 0x00; p[0x4A] = 0x00; p[0x4B] = 0x00;
    p[0x4C] = 0x00; p[0x4D] = 0x10; p[0x4E] = 0x00; p[0x4F] = 0x00;
    /* Notify cfg capability at 0x50 (len 20): BAR4 offset 0x2000, mult 4. */
    p[0x50] = 0x09; p[0x51] = 0x64; p[0x52] = 20; p[0x53] = 2; p[0x54] = 4;
    p[0x58] = 0x00; p[0x59] = 0x20; p[0x5A] = 0x00; p[0x5B] = 0x00;
    p[0x5C] = 0x00; p[0x5D] = 0x10; p[0x5E] = 0x00; p[0x5F] = 0x00;
    p[0x60] = 0x04; p[0x61] = 0x00; p[0x62] = 0x00; p[0x63] = 0x00;
    /* Device cfg capability at 0x64 (len 16): BAR4 offset 0x3000. */
    p[0x64] = 0x09; p[0x65] = 0x00; p[0x66] = 16; p[0x67] = 4; p[0x68] = 4;
    p[0x6C] = 0x00; p[0x6D] = 0x30; p[0x6E] = 0x00; p[0x6F] = 0x00;
    p[0x70] = 0x00; p[0x71] = 0x10; p[0x72] = 0x00; p[0x73] = 0x00;
    return 0;
}

static uint32_t sk_pci_read32(struct sk_net_ctrl *c, uint64_t addr) {
    uint32_t bus = (uint32_t)((addr >> 20) & 0xFF);
    uint32_t dev = (uint32_t)((addr >> 15) & 0x1F);
    uint32_t fn = (uint32_t)((addr >> 12) & 0x7);
    uint32_t off = (uint32_t)(addr & 0xFFC);
    if (bus != 0 || dev != 1 || fn != 0) return 0xFFFFFFFFu;
    if (off + 4 > sizeof(c->pci_cfg)) return 0;
    return (uint32_t)c->pci_cfg[off] | ((uint32_t)c->pci_cfg[off + 1] << 8) |
           ((uint32_t)c->pci_cfg[off + 2] << 16) | ((uint32_t)c->pci_cfg[off + 3] << 24);
}

static void sk_pci_write32(struct sk_net_ctrl *c, uint64_t addr, uint32_t value) {
    uint32_t off = (uint32_t)(addr & 0xFFC);
    if (off + 4 > sizeof(c->pci_cfg)) return;
    if (off == 0x04) {
        /* Command register only; status/PCI capability bit is read-only. */
        c->pci_cfg[off] = (uint8_t)(value & 0xFF);
        c->pci_cfg[off + 1] = (uint8_t)((value >> 8) & 0xFF);
        c->pci_cmd = value & 0xFFFF;
        return;
    }
    if (off == 0x20) c->pci_bar4 = value;
    for (int i = 0; i < 4; i++) c->pci_cfg[off + (uint32_t)i] = (uint8_t)(value >> (8 * i));
}

static uint8_t *sk_dma_ptr(uint64_t token) {
    if (token < SK_DMA_PHYS_BASE || token >= SK_DMA_PHYS_BASE + SK_DMA_SIZE) return NULL;
    return (uint8_t *)(uintptr_t)(SK_DMA_VA + (token - SK_DMA_PHYS_BASE));
}

static void raw_write_all(int fd, const void *buf, size_t len);
static uint64_t now_ns(void);

struct sk_vq_desc_emu {
    uint64_t addr;
    uint32_t len;
    uint16_t flags;
    uint16_t next;
};

struct sk_vq_avail_emu {
    uint16_t flags;
    uint16_t idx;
    uint16_t ring[SK_VQ_SIZE];
};

struct sk_vq_used_elem_emu {
    uint32_t id;
    uint32_t len;
};

struct sk_vq_used_emu {
    uint16_t flags;
    uint16_t idx;
    struct sk_vq_used_elem_emu ring[SK_VQ_SIZE];
};

static int sk_dns_skip_name(const uint8_t *buf, size_t len, size_t *pos) {
    size_t p = *pos;
    int guard = 0;
    while (p < len && guard++ < 128) {
        uint8_t c = buf[p];
        if (c == 0) {
            *pos = p + 1;
            return 0;
        }
        if ((c & 0xC0) == 0xC0) {
            if (p + 1 >= len) return -1;
            *pos = p + 2;
            return 0;
        }
        p += (size_t)c + 1;
    }
    return -1;
}

/* Raw UDP A-record fallback for hosts where bionic's netd resolver returns
 * EAI_NODATA in the forked bridge process. */
static int sk_dns_query_udp(const char *name, uint8_t out[4]) {
    uint8_t query[512];
    memset(query, 0, sizeof(query));
    uint16_t id = (uint16_t)((now_ns() ^ (uint64_t)getpid()) & 0xFFFF);
    query[0] = (uint8_t)(id >> 8);
    query[1] = (uint8_t)id;
    query[2] = 0x01; /* recursion desired */
    query[5] = 1;    /* QDCOUNT = 1 */
    size_t p = 12;
    const char *s = name;
    while (*s) {
        const char *dot = strchr(s, '.');
        size_t label = dot ? (size_t)(dot - s) : strlen(s);
        if (label == 0 || label > 63 || p + label + 5 > sizeof(query)) return -1;
        query[p++] = (uint8_t)label;
        memcpy(query + p, s, label);
        p += label;
        if (!dot) break;
        s = dot + 1;
    }
    query[p++] = 0;
    query[p++] = 0; query[p++] = 1; /* A */
    query[p++] = 0; query[p++] = 1; /* IN */
    size_t qlen = p;

    uint8_t servers[4][4];
    int server_count = 0;
    FILE *routes = fopen("/proc/net/route", "r");
    if (routes) {
        char line[256];
        (void)fgets(line, sizeof(line), routes);
        while (fgets(line, sizeof(line), routes)) {
            char iface[32];
            unsigned dest = 0, gw = 0, flags = 0;
            if (sscanf(line, "%31s %x %x %x", iface, &dest, &gw, &flags) == 4 &&
                dest == 0 && gw != 0) {
                servers[server_count][0] = (uint8_t)(gw & 0xFF);
                servers[server_count][1] = (uint8_t)((gw >> 8) & 0xFF);
                servers[server_count][2] = (uint8_t)((gw >> 16) & 0xFF);
                servers[server_count][3] = (uint8_t)((gw >> 24) & 0xFF);
                server_count++;
                break;
            }
        }
        fclose(routes);
    }
    static const uint8_t public_dns[3][4] = {
        {1, 1, 1, 1}, {8, 8, 8, 8}, {9, 9, 9, 9},
    };
    for (int i = 0; i < 3 && server_count < 4; i++) {
        int duplicate = 0;
        for (int j = 0; j < server_count; j++)
            if (memcmp(servers[j], public_dns[i], 4) == 0) duplicate = 1;
        if (!duplicate) memcpy(servers[server_count++], public_dns[i], 4);
    }

    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) {
        /* Android restricted networking mode / background firewall reports
           this as EPERM or ECONNREFUSED at socket() time. */
        fprintf(stderr, "[net-bridge] host socket blocked: %s\r\n", strerror(errno));
        return -1;
    }
    for (int si = 0; si < server_count; si++) {
        struct sockaddr_in sa;
        memset(&sa, 0, sizeof(sa));
        sa.sin_family = AF_INET;
        sa.sin_port = htons(53);
        memcpy(&sa.sin_addr, servers[si], 4);
        if (sendto(fd, query, qlen, 0, (struct sockaddr *)&sa, sizeof(sa)) < 0) continue;
        struct pollfd pfd = {.fd = fd, .events = POLLIN};
        int ready = poll(&pfd, 1, 1500);
        if (ready <= 0) continue;
        uint8_t answer[1500];
        ssize_t n = recv(fd, answer, sizeof(answer), 0);
        if (n < 12 || memcmp(answer, query, 2) != 0) continue;
        if ((answer[2] & 0x80) == 0 || (answer[3] & 0x0F) != 0) continue;
        uint16_t qd = (uint16_t)((answer[4] << 8) | answer[5]);
        uint16_t an = (uint16_t)((answer[6] << 8) | answer[7]);
        size_t pos = 12;
        int bad = 0;
        for (int i = 0; i < qd; i++) {
            if (sk_dns_skip_name(answer, (size_t)n, &pos) != 0 || pos + 4 > (size_t)n) {
                bad = 1;
                break;
            }
            pos += 4;
        }
        if (bad) continue;
        for (int i = 0; i < an; i++) {
            if (sk_dns_skip_name(answer, (size_t)n, &pos) != 0 || pos + 10 > (size_t)n) break;
            uint16_t rtype = (uint16_t)((answer[pos] << 8) | answer[pos + 1]);
            uint16_t rdlen = (uint16_t)((answer[pos + 8] << 8) | answer[pos + 9]);
            pos += 10;
            if (pos + rdlen > (size_t)n) break;
            if (rtype == 1 && rdlen == 4) {
                memcpy(out, answer + pos, 4);
                close(fd);
                return 0;
            }
            pos += rdlen;
        }
    }
    close(fd);
    return -1;
}

static int sk_host_resolve(void *ctx, const char *name, uint8_t ip[4]) {
    (void)ctx;
    struct addrinfo hints;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_STREAM;
    struct addrinfo *result = NULL;
    int rc = getaddrinfo(name, NULL, &hints, &result);
    if (rc == 0 && result) {
        struct sockaddr_in *sa = (struct sockaddr_in *)result->ai_addr;
        memcpy(ip, &sa->sin_addr, 4);
        freeaddrinfo(result);
        if (ip[0] != 0) return 0;
    }
    if (result) freeaddrinfo(result);
    if (sk_dns_query_udp(name, ip) == 0) {
        fprintf(stderr, "[net-bridge] resolved %s -> %u.%u.%u.%u\r\n", name, ip[0], ip[1],
                ip[2], ip[3]);
        return 0;
    }
    fprintf(stderr, "[net-bridge] resolve %s failed: %s (%d)\r\n", name,
            rc ? gai_strerror(rc) : "empty", rc);
    return -1;
}

static void sk_emulator_main(void) {
    signal(SIGPIPE, SIG_IGN);
    prctl(PR_SET_PDEATHSIG, SIGKILL);
    struct nb_dev *dev = calloc(1, sizeof(*dev));
    struct nb_queue *frames = calloc(1, sizeof(*frames));
    if (!dev || !frames) _exit(127);
    nb_init(dev, SK_DEV_MAC, sk_host_resolve, NULL);
    nb_queue_init(frames);
    uint8_t ready_announced = 0;
    uint16_t tx_last = 0, tx_used = 0, rx_last = 0, rx_used = 0;
    for (;;) {
        struct sk_net_ctrl *c = sk_ctrl();
        uint32_t status = __atomic_load_n(&c->status, __ATOMIC_ACQUIRE);
        if (c->magic != SK_CTRL_MAGIC || (status & 4) == 0) {
            ready_announced = 0;
            tx_last = tx_used = rx_last = rx_used = 0;
            struct timespec ts = {0, 5 * 1000 * 1000};
            nanosleep(&ts, NULL);
            continue;
        }
        if (!ready_announced) {
            static const char msg[] = "[net-bridge] virtio-net ready\r\n";
            raw_write_all(2, msg, sizeof(msg) - 1);
            ready_announced = 1;
        }
        uint64_t rx_desc_tok = __atomic_load_n(&c->q[0].desc, __ATOMIC_ACQUIRE);
        uint64_t rx_avail_tok = __atomic_load_n(&c->q[0].driver, __ATOMIC_ACQUIRE);
        uint64_t rx_used_tok = __atomic_load_n(&c->q[0].device, __ATOMIC_ACQUIRE);
        uint64_t tx_desc_tok = __atomic_load_n(&c->q[1].desc, __ATOMIC_ACQUIRE);
        uint64_t tx_avail_tok = __atomic_load_n(&c->q[1].driver, __ATOMIC_ACQUIRE);
        uint64_t tx_used_tok = __atomic_load_n(&c->q[1].device, __ATOMIC_ACQUIRE);
        uint64_t rx_enable = __atomic_load_n(&c->q[0].enable, __ATOMIC_ACQUIRE);
        uint64_t tx_enable = __atomic_load_n(&c->q[1].enable, __ATOMIC_ACQUIRE);
        volatile struct sk_vq_desc_emu *rx_desc =
            (volatile struct sk_vq_desc_emu *)sk_dma_ptr(rx_desc_tok);
        volatile struct sk_vq_avail_emu *rx_avail =
            (volatile struct sk_vq_avail_emu *)sk_dma_ptr(rx_avail_tok);
        volatile struct sk_vq_used_emu *rx_used_ring =
            (volatile struct sk_vq_used_emu *)sk_dma_ptr(rx_used_tok);
        volatile struct sk_vq_desc_emu *tx_desc =
            (volatile struct sk_vq_desc_emu *)sk_dma_ptr(tx_desc_tok);
        volatile struct sk_vq_avail_emu *tx_avail =
            (volatile struct sk_vq_avail_emu *)sk_dma_ptr(tx_avail_tok);
        volatile struct sk_vq_used_emu *tx_used_ring =
            (volatile struct sk_vq_used_emu *)sk_dma_ptr(tx_used_tok);
        if (!rx_desc || !rx_avail || !rx_used_ring || !tx_desc || !tx_avail || !tx_used_ring ||
            !rx_enable || !tx_enable) {
            struct timespec ts = {0, 2 * 1000 * 1000};
            nanosleep(&ts, NULL);
            continue;
        }
        /* Consume guest TX descriptors and hand frames to the bridge. */
        uint16_t tx_avail_idx = __atomic_load_n((volatile uint16_t *)&tx_avail->idx, __ATOMIC_ACQUIRE);
        int guard = 0;
        while (tx_last != tx_avail_idx && guard++ < SK_VQ_SIZE) {
            uint16_t slot = tx_avail->ring[tx_last % SK_VQ_SIZE];
            struct sk_vq_desc_emu d;
            d.addr = 0;
            d.len = 0;
            if (slot < SK_VQ_SIZE) {
                d.addr = tx_desc[slot].addr;
                d.len = tx_desc[slot].len;
                if (d.len >= 12 && d.len <= 4096) {
                    uint8_t *buf = sk_dma_ptr(d.addr);
                    if (buf) nb_input(dev, buf + 12, d.len - 12, frames);
                }
                volatile struct sk_vq_used_elem_emu *ue =
                    &tx_used_ring->ring[tx_used % SK_VQ_SIZE];
                ue->id = slot;
                ue->len = d.len;
            }
            tx_used++;
            tx_last++;
            __atomic_store_n((volatile uint16_t *)&tx_used_ring->idx, tx_used, __ATOMIC_RELEASE);
        }
        nb_poll(dev, nb_monotonic_ms(), frames);
        /* Deliver queued host frames into guest RX descriptors. */
        while (frames->count > 0) {
            uint16_t rx_avail_idx =
                __atomic_load_n((volatile uint16_t *)&rx_avail->idx, __ATOMIC_ACQUIRE);
            if (rx_last == rx_avail_idx) break;
            struct nb_frame *f = nb_queue_peek(frames);
            if (!f) break;
            uint16_t slot = rx_avail->ring[rx_last % SK_VQ_SIZE];
            if (slot >= SK_VQ_SIZE) {
                rx_last++;
                continue;
            }
            struct sk_vq_desc_emu d;
            d.addr = rx_desc[slot].addr;
            d.len = rx_desc[slot].len;
            uint8_t *buf = sk_dma_ptr(d.addr);
            if (!buf || d.len < 12 + f->len) {
                rx_last++;
                nb_queue_pop(frames);
                continue;
            }
            for (int i = 0; i < 12; i++) buf[i] = 0;
            memcpy(buf + 12, f->data, f->len);
            volatile struct sk_vq_used_elem_emu *ue =
                &rx_used_ring->ring[rx_used % SK_VQ_SIZE];
            ue->id = slot;
            ue->len = (uint32_t)(12 + f->len);
            rx_used++;
            rx_last++;
            __atomic_store_n((volatile uint16_t *)&rx_used_ring->idx, rx_used, __ATOMIC_RELEASE);
            nb_queue_pop(frames);
        }
        struct timespec ts = {0, 1000 * 1000};
        nanosleep(&ts, NULL);
    }
}

static void sigsegv_handler(int sig, siginfo_t *info, void *ctx) {
    (void)sig;
    uint64_t fault = (uint64_t)(uintptr_t)info->si_addr;
    if (sk_net_enabled && fault >= SK_BAR_VA && fault < SK_BAR_VA + SK_BAR_SIZE) {
        ucontext_t *uc = (ucontext_t *)ctx;
        struct sigcontext *sc = &uc->uc_mcontext;
        uint32_t insn = *(const uint32_t *)(uintptr_t)sc->pc;
        unsigned size_code = (insn >> 30) & 3u;
        unsigned opc = (insn >> 22) & 3u;
        unsigned rt = insn & 0x1Fu;
        if ((insn & 0x3F000000u) == 0x39000000u) {
            unsigned size = 1u << size_code;
            uint32_t off = (uint32_t)(fault - SK_BAR_VA);
            if (opc == 0) { /* STRB/STRH/STR/STR X */
                uint64_t value = rt == 31 ? 0 : sc->regs[rt];
                sk_bar_write(sk_ctrl(), off, value, size);
                sc->pc += 4;
                return;
            }
            if (opc == 1) { /* LDRB/LDRH/LDR/LDR X */
                uint64_t value = sk_bar_read(sk_ctrl(), off, size);
                if (rt < 31) sc->regs[rt] = value;
                sc->pc += 4;
                return;
            }
        }
        static const char msg[] = "[skernel] unhandled BAR fault\r\n";
        raw_write_all(2, msg, sizeof(msg) - 1);
        _exit(139);
    }
    static const char msg[] = "[skernel] fatal SIGSEGV outside emulated BAR\r\n";
    raw_write_all(2, msg, sizeof(msg) - 1);
    _exit(139);
}

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void raw_write_all(int fd, const void *buf, size_t len) {
    const char *p = buf;
    while (len) {
        ssize_t n = write(fd, p, len);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            break;
        }
        p += n;
        len -= (size_t)n;
    }
}

static int guest_range_ok(uint64_t addr, uint64_t len) {
    if (addr < 0x40000000ULL || len > 0x10000000ULL) return 0;
    return addr + len > addr && addr + len < 0x80000000ULL;
}

static int read_guest_cstr(uint64_t ptr, char *out, size_t cap) {
    if (cap == 0 || ptr < 0x40000000ULL || ptr >= 0x80000000ULL) return -1;
    for (size_t i = 0; i < cap; i++) {
        uint64_t addr = ptr + i;
        if (addr < 0x40000000ULL || addr >= 0x80000000ULL) return -1;
        char c = *(const char *)(uintptr_t)addr;
        out[i] = c;
        if (c == '\0') return (int)i;
    }
    return -1;
}

/* Resolve a guest path against the guest cwd and reject escapes above "/". */
static int normalize_guest_path(const char *path, char *out, size_t cap) {
    char combined[SILVER_PATH_MAX * 2 + 4];
    if (path[0] == '/') {
        if (snprintf(combined, sizeof(combined), "%s", path) >= (int)sizeof(combined)) return -1;
    } else {
        if (snprintf(combined, sizeof(combined), "%s/%s", guest_cwd, path) >=
            (int)sizeof(combined)) {
            return -1;
        }
    }
    char *parts[64];
    size_t lengths[64];
    int count = 0;
    char *save = NULL;
    for (char *tok = strtok_r(combined, "/", &save); tok != NULL;
         tok = strtok_r(NULL, "/", &save)) {
        if (strcmp(tok, ".") == 0) continue;
        if (strcmp(tok, "..") == 0) {
            if (count > 0) count--;
            continue;
        }
        size_t len = strlen(tok);
        if (len == 0 || len > 190 || count >= 64) return -1;
        parts[count] = tok;
        lengths[count] = len;
        count++;
    }
    if (cap < 2) return -1;
    size_t used = 0;
    out[used++] = '/';
    for (int i = 0; i < count; i++) {
        size_t need = lengths[i] + (i > 0 ? 1 : 0);
        if (used + need + 1 > cap) return -1;
        if (i > 0) out[used++] = '/';
        memcpy(out + used, parts[i], lengths[i]);
        used += lengths[i];
    }
    out[used] = '\0';
    return (int)used;
}

static int guest_path_to_host(uint64_t ptr, char *guest_out, char *host_out, size_t host_cap) {
    char raw[SILVER_PATH_MAX];
    if (read_guest_cstr(ptr, raw, sizeof(raw)) < 0) return -1;
    if (normalize_guest_path(raw, guest_out, SILVER_PATH_MAX) < 0) return -1;
    int n;
    if (strcmp(guest_out, "/") == 0) {
        n = snprintf(host_out, host_cap, "%s", host_root);
    } else {
        n = snprintf(host_out, host_cap, "%s%s", host_root, guest_out);
    }
    if (n < 0 || (size_t)n >= host_cap) return -1;
    return 0;
}

static void init_vfs_root(void) {
    const char *root = getenv("SKERNEL_ROOT");
    if (root && *root) {
        snprintf(host_root, sizeof(host_root), "%s", root);
    } else {
        snprintf(host_root, sizeof(host_root), "sfsroot");
    }
    mkdir(host_root, 0755);
    char sub[1200];
    snprintf(sub, sizeof(sub), "%s/sfs", host_root);
    mkdir(sub, 0755);
    snprintf(sub, sizeof(sub), "%s/tmp", host_root);
    mkdir(sub, 0755);
    const char *progs = getenv("SKERNEL_PROGS");
    snprintf(progs_dir, sizeof(progs_dir), "%s", (progs && *progs) ? progs : "progs");
    snprintf(guest_cwd, sizeof(guest_cwd), "/");
    guest_args[0] = '\0';
}

static int fs_usage_walk(const char *host, int depth, struct silver_fs_usage *usage) {
    if (depth > 32) return -1;
    struct stat st;
    if (lstat(host, &st) != 0) return -1;
    usage->inodes++;
    usage->data_blocks += (uint64_t)st.st_blocks;
    usage->metadata_blocks++;
    if (!S_ISDIR(st.st_mode)) return 0;
    DIR *dir = opendir(host);
    if (!dir) return -1;
    struct dirent *ent;
    while ((ent = readdir(dir)) != NULL) {
        if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) continue;
        char child[2048];
        if (snprintf(child, sizeof(child), "%s/%s", host, ent->d_name) >=
            (int)sizeof(child)) {
            continue;
        }
        if (fs_usage_walk(child, depth + 1, usage) != 0) {
            /* Keep accounting best effort for unreadable descendants. */
        }
    }
    closedir(dir);
    return 0;
}

static void ipc_ensure_self(void) {
    if (!ipc_state) return;
    pid_t self = getpid();
    struct ipc_task *free_slot = NULL;
    for (int i = 0; i < IPC_MAX_TASKS; i++) {
        struct ipc_task *task = &ipc_state->tasks[i];
        if (task->pid == (uint64_t)self) return;
        if (task->pid == 0 && !free_slot) free_slot = task;
    }
    if (free_slot) memset(free_slot, 0, sizeof(*free_slot));
    if (free_slot) free_slot->pid = (uint64_t)self;
}

static struct ipc_task *ipc_find_pid(uint64_t pid) {
    if (!ipc_state || pid == 0) return NULL;
    for (int i = 0; i < IPC_MAX_TASKS; i++) {
        if (ipc_state->tasks[i].pid == pid) return &ipc_state->tasks[i];
    }
    return NULL;
}

/* Publishes a task-table slot for a child pid. The parent calls this before
   releasing the child (and before returning spawn), so task_alive/task_list
   never observe a fork gap; the child refreshes its own slot on entry. */
static struct ipc_task *ipc_register_pid(pid_t pid, uint64_t program, uint64_t argument) {
    if (!ipc_state || pid <= 0) return NULL;
    struct ipc_task *task = ipc_find_pid((uint64_t)pid);
    if (!task) {
        for (int i = 0; i < IPC_MAX_TASKS; i++) {
            if (ipc_state->tasks[i].pid == 0) {
                task = &ipc_state->tasks[i];
                memset(task, 0, sizeof(*task));
                task->pid = (uint64_t)pid;
                break;
            }
        }
    }
    if (task) {
        task->program = program;
        task->argument = argument;
    }
    return task;
}

static void ipc_set_self_program(uint64_t program, uint64_t argument) {
    ipc_register_pid(getpid(), program, argument);
}

static void ipc_remove_self(void) {
    if (!ipc_state) return;
    pid_t self = getpid();
    struct ipc_task *task = ipc_find_pid((uint64_t)self);
    if (task) memset(task, 0, sizeof(*task));
}

static int ipc_task_alive(uint64_t pid) {
    struct ipc_task *task = ipc_find_pid(pid);
    if (!task) return 0;
    if (pid == (uint64_t)getpid()) return 1;
    return kill((pid_t)pid, 0) == 0;
}

/* Returns a live task running `program`, if one is already published in the
   shared table. Used to keep the singleton services (silverd init and the
   interactive Howl shell) from being spawned twice into the same stdin. */
static uint64_t ipc_live_program(uint64_t program) {
    if (!ipc_state || program == 0) return 0;
    for (int i = 0; i < IPC_MAX_TASKS; i++) {
        struct ipc_task *task = &ipc_state->tasks[i];
        if (task->pid == 0 || task->program != program) continue;
        if (ipc_task_alive(task->pid)) return task->pid;
    }
    return 0;
}

static int ipc_register_name(const char *name) {
    ipc_ensure_self();
    struct ipc_task *task = ipc_find_pid((uint64_t)getpid());
    if (!task) return -1;
    memset(task->name, 0, sizeof(task->name));
    strncpy(task->name, name, sizeof(task->name) - 1);
    return 0;
}

static uint64_t ipc_lookup_name(const char *name) {
    if (!ipc_state || name[0] == '\0') return 0;
    for (int i = 0; i < IPC_MAX_TASKS; i++) {
        struct ipc_task *task = &ipc_state->tasks[i];
        if (task->pid == 0 || task->name[0] == '\0') continue;
        if (strcmp(task->name, name) != 0) continue;
        if (ipc_task_alive(task->pid)) return task->pid;
        memset(task, 0, sizeof(*task));
    }
    return 0;
}

static uint64_t ipc_send_message(uint64_t target, const struct ipc_message *msg) {
    if (!ipc_state) return IPC_SYSCALL_ERROR;
    struct ipc_task *task = ipc_find_pid(target);
    if (!task || !ipc_task_alive(target)) return IPC_SYSCALL_ERROR;
    uint32_t next = (task->head + 1) % IPC_MAILBOX_DEPTH;
    if (next == task->tail) return IPC_SYSCALL_ERROR;
    struct ipc_message stored = *msg;
    stored.sender = (uint64_t)getpid();
    task->mailbox[task->head] = stored;
    task->head = next;
    return 0;
}

/* Mirrors the in-kernel Silver mailbox: a_ms==0 polls, a_ms==~0 waits
   without a deadline, any other value is a timeout in 10 ms ticks. A message
   already queued wins over an expired deadline. */
static uint64_t ipc_receive_message(uint64_t buffer, uint64_t timeout_ticks) {
    if (!ipc_state) return IPC_SYSCALL_ERROR;
    ipc_ensure_self();
    struct ipc_task *task = ipc_find_pid((uint64_t)getpid());
    if (!task) return IPC_SYSCALL_ERROR;
    int infinite = timeout_ticks == ~0ULL;
    uint64_t deadline = 0;
    if (!infinite) {
        uint64_t now = now_ns();
        uint64_t wait_ns = timeout_ticks > (~0ULL / 10000000ULL)
                               ? (~0ULL / 2)
                               : timeout_ticks * 10000000ULL;
        deadline = wait_ns > ~0ULL - now ? ~0ULL : now + wait_ns;
    }
    for (;;) {
        if (task->head != task->tail) {
            struct ipc_message msg = task->mailbox[task->tail];
            task->tail = (task->tail + 1) % IPC_MAILBOX_DEPTH;
            memcpy((void *)(uintptr_t)buffer, &msg, sizeof(msg));
            return 0;
        }
        if (!infinite) {
            if (timeout_ticks == 0 || now_ns() >= deadline) return IPC_SYSCALL_TIMEOUT;
        }
        struct timespec ts;
        ts.tv_sec = 0;
        ts.tv_nsec = 1000000L; /* 1 ms poll keeps host CPU use low */
        nanosleep(&ts, NULL);
    }
}

static int remember_child(pid_t pid) {
    for (int i = 0; i < 64; i++) {
        if (child_pids[i] == 0) {
            child_pids[i] = pid;
            return 1;
        }
    }
    return 0;
}

static int child_known(pid_t pid) {
    for (int i = 0; i < 64; i++) {
        if (child_pids[i] == pid) return 1;
    }
    return 0;
}

static void forget_child(pid_t pid) {
    for (int i = 0; i < 64; i++) {
        if (child_pids[i] == pid) child_pids[i] = 0;
    }
}

static const char *program_image_name(uint64_t program) {
    switch (program) {
    case 1: return "silverd";
    case 2: return "scout";
    case 3: return "howl";
    case 4: return "howler";
    case 5: return "ls";
    case 6: return "cat";
    case 7: return "echo";
    case 8: return "say";
    case 9: return "sl";
    case 12: return "net_driver";
    case 13: return "net_server";
    case 19: return "utils";
    default: return NULL;
    }
}

/* Resolves the program id of the ELF started directly by libskernel, so the
   root task (silverd in the app) is visible to find_task_id/task_list just
   like a spawned child. */
static uint64_t program_id_for_path(const char *path) {
    const char *base = strrchr(path, '/');
    base = base ? base + 1 : path;
    if (strcmp(base, "silverd") == 0) return 1;
    if (strcmp(base, "scout") == 0) return 2;
    if (strcmp(base, "howl") == 0 || strcmp(base, "silvershell") == 0) return 3;
    if (strcmp(base, "howler") == 0 || strcmp(base, "uart_driver") == 0) return 4;
    if (strcmp(base, "ls") == 0) return 5;
    if (strcmp(base, "cat") == 0) return 6;
    if (strcmp(base, "echo") == 0) return 7;
    if (strcmp(base, "say") == 0) return 8;
    if (strcmp(base, "sl") == 0) return 9;
    if (strcmp(base, "net_driver") == 0) return 12;
    if (strcmp(base, "net_server") == 0) return 13;
    if (strcmp(base, "utils") == 0) return 19;
    return 0;
}

/* Forks a normal child process, replaces its low-VA guest image with the
   selected static Silver ELF, and resumes that ELF through the inherited
   SIGSYS return path. The parent keeps the shell state. */
static uint64_t spawn_image(const char *path, uint64_t program, uint64_t argument,
                            const char *args, struct sigcontext *sc) {
    if (access(path, R_OK) != 0) return SILVER_SYSCALL_ERROR;
    if (strlen(args) >= sizeof(guest_args)) return SILVER_SYSCALL_ERROR;

    int syncfd[2];
    if (pipe(syncfd) != 0) return SILVER_SYSCALL_ERROR;
    pid_t pid = fork();
    if (pid < 0) {
        close(syncfd[0]);
        close(syncfd[1]);
        return SILVER_SYSCALL_ERROR;
    }
    if (pid == 0) {
        close(syncfd[1]);
        char ready = 0;
        while (read(syncfd[0], &ready, 1) < 0 && errno == EINTR) {}
        close(syncfd[0]);
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        if (getppid() == 1) _exit(127);
        ipc_set_self_program(program, argument);
        uint64_t old_lo = guest_map_lo;
        uint64_t old_hi = guest_map_hi;
        if (old_hi > old_lo) {
            munmap((void *)(uintptr_t)old_lo, (size_t)(old_hi - old_lo));
        }
        munmap((void *)(uintptr_t)SILVER_GUEST_STACK_BASE, SILVER_GUEST_STACK_SIZE);
        snprintf(guest_args, sizeof(guest_args), "%s", args);
        uint64_t entry = 0, sp = 0;
        if (load_guest(path, &entry, &sp) != 0) _exit(127);
        for (int i = 1; i <= 30; i++) sc->regs[i] = 0;
        sc->sp = sp;
        sc->pc = entry;
        return argument;
    }
    close(syncfd[0]);
    if (!remember_child(pid)) {
        close(syncfd[1]);
        kill(pid, SIGKILL);
        waitpid(pid, NULL, 0);
        return SILVER_SYSCALL_ERROR;
    }
    ipc_register_pid(pid, program, argument);
    char go = 1;
    while (write(syncfd[1], &go, 1) < 0 && errno == EINTR) {}
    close(syncfd[1]);
    return (uint64_t)pid;
}

/* Host Android/Linux binary spawn used by `linuxrun` evaluation inside the
   APK sandbox. The path is a host absolute path (for example
   /system/bin/app_process64); argv[0] is the path and optional packed
   NUL-separated args become argv[1..]. The child keeps the app UID/SELinux
   domain and inherits stdio so its output reaches the APK session log. */
static uint64_t spawn_linux(const char *host_path, const char *packed, size_t packed_len) {
    if (!host_path[0] || access(host_path, X_OK) != 0) return SILVER_SYSCALL_ERROR;
    if (packed_len > 512) return SILVER_SYSCALL_ERROR;
    pid_t pid = fork();
    if (pid < 0) return SILVER_SYSCALL_ERROR;
    if (pid == 0) {
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        if (getppid() == 1) _exit(127);
        const char *linux_data = getenv("SKERNEL_LINUX_DATA");
        if (linux_data && linux_data[0]) setenv("ANDROID_DATA", linux_data, 1);
        char store[513];
        if (packed_len > 0) memcpy(store, packed, packed_len);
        store[packed_len] = '\0';
        char *argv[20];
        int argc = 0;
        argv[argc++] = (char *)host_path;
        size_t pos = 0;
        while (pos < packed_len && argc < 18) {
            while (pos < packed_len && store[pos] == '\0') pos++;
            if (pos >= packed_len) break;
            argv[argc++] = &store[pos];
            while (pos < packed_len && store[pos] != '\0') pos++;
        }
        argv[argc] = NULL;
        execv(host_path, argv);
        int err = errno;
        char msg[256];
        int n = snprintf(msg, sizeof(msg), "[skernel] linux exec %s failed: %s\n",
                         host_path, strerror(err));
        if (n > 0) raw_write_all(2, msg, (size_t)n);
        _exit(127);
    }
    if (!remember_child(pid)) {
        kill(pid, SIGKILL);
        waitpid(pid, NULL, 0);
        return SILVER_SYSCALL_ERROR;
    }
    ipc_register_pid(pid, 0, 0);
    return (uint64_t)pid;
}

static uint64_t spawn_program(uint64_t program, uint64_t argument, const char *args,
                              struct sigcontext *sc) {
    /* The init supervisor and the interactive shell are singletons: a stray
       `bg silverd` / `spawn howl` must not put a second shell on the app
       pipe (which would steal bytes from the active command line). */
    if (program == 1 || program == 3) {
        uint64_t existing = ipc_live_program(program);
        if (existing != 0) return existing;
    }
    const char *name = program_image_name(program);
    if (!name) return SILVER_SYSCALL_ERROR;
    char path[1400];
    if (snprintf(path, sizeof(path), "%s/%s", progs_dir, name) >= (int)sizeof(path))
        return SILVER_SYSCALL_ERROR;
    return spawn_image(path, program, argument, args, sc);
}

static uint64_t wait_child(uint64_t cap) {
    if (cap == 0 || cap > 0x7fffffffULL) return SILVER_SYSCALL_ERROR;
    pid_t pid = (pid_t)cap;
    if (!child_known(pid)) return SILVER_SYSCALL_ERROR;
    int status = 0;
    pid_t result;
    do {
        result = waitpid(pid, &status, 0);
    } while (result < 0 && errno == EINTR);
    if (result < 0) return SILVER_SYSCALL_ERROR;
    forget_child(pid);
    struct ipc_task *task = ipc_find_pid((uint64_t)pid);
    if (task) memset(task, 0, sizeof(*task));
    if (WIFEXITED(status)) return (uint64_t)WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return (uint64_t)(128 + WTERMSIG(status));
    return SILVER_SYSCALL_ERROR;
}

static uint64_t handle_silver_syscall(struct sigcontext *sc) {
    uint64_t nr = sc->regs[8];
    uint64_t a0 = sc->regs[0];
    uint64_t a1 = sc->regs[1];
    uint64_t a2 = sc->regs[2];
    uint64_t a3 = sc->regs[3];

    switch (nr) {
    case SYS_PRINT:
        if (guest_range_ok(a0, a1)) raw_write_all(1, (const void *)(uintptr_t)a0, (size_t)a1);
        return 0;
    case SYS_KLOG:
        if (guest_range_ok(a0, a1)) raw_write_all(2, (const void *)(uintptr_t)a0, (size_t)a1);
        return 0;
    case SYS_PRINT_DEC: {
        char buf[32];
        int n = snprintf(buf, sizeof(buf), "%llu", (unsigned long long)a0);
        if (n > 0) raw_write_all(1, buf, (size_t)n);
        return 0;
    }
    case SYS_PRINT_HEX: {
        char buf[32];
        int n = snprintf(buf, sizeof(buf), "0x%llx", (unsigned long long)a0);
        if (n > 0) raw_write_all(1, buf, (size_t)n);
        return 0;
    }
    case SYS_SLEEP: {
        struct timespec ts;
        ts.tv_sec = (time_t)(a0 / 1000ULL);
        ts.tv_nsec = (long)((a0 % 1000ULL) * 1000000ULL);
        while (nanosleep(&ts, &ts) < 0 && errno == EINTR) {}
        return 0;
    }
    case SYS_UPTIME: {
        uint64_t elapsed = now_ns() - start_ns;
        return elapsed / 10000000ULL; /* Silver ticks are 100 Hz. */
    }
    case SYS_READ: {
        unsigned char byte = 0;
        for (;;) {
            ssize_t n = read(0, &byte, 1);
            if (n == 1) return (uint64_t)byte;
            if (n < 0 && errno == EINTR) continue;
            if (n == 0) {
                /* Keep an EOF'd pipe from turning the shell's poll into a
                   100% CPU loop; a real input pipe wakes up immediately. */
                usleep(20000);
            }
            return SILVER_SYSCALL_ERROR;
        }
    }
    case SYS_WHOAMI:
        return (uint64_t)getpid();
    case SYS_MEMINFO: {
        if (!guest_range_ok(a0, sizeof(uint64_t) * 3)) return SILVER_SYSCALL_ERROR;
        long pages = sysconf(_SC_PHYS_PAGES);
        long avail = sysconf(_SC_AVPHYS_PAGES);
        long page = sysconf(_SC_PAGESIZE);
        uint64_t total = (pages > 0 && page > 0) ? (uint64_t)pages * (uint64_t)page : 0;
        uint64_t free = (avail > 0 && page > 0) ? (uint64_t)avail * (uint64_t)page : 0;
        uint64_t info[3] = {total, total > free ? total - free : 0, free};
        memcpy((void *)(uintptr_t)a0, info, sizeof(info));
        return 0;
    }
    case SYS_MEMINFO_V2: {
        if (!guest_range_ok(a0, sizeof(uint64_t) * 12)) return SILVER_SYSCALL_ERROR;
        long pages = sysconf(_SC_PHYS_PAGES);
        long avail = sysconf(_SC_AVPHYS_PAGES);
        long page = sysconf(_SC_PAGESIZE);
        uint64_t total = (pages > 0 && page > 0) ? (uint64_t)pages * (uint64_t)page : 0;
        uint64_t free = (avail > 0 && page > 0) ? (uint64_t)avail * (uint64_t)page : 0;
        uint64_t info[12] = {2, sizeof(info), total,
                             total > free ? total - free : 0, free,
                             0, 0, 0, 0, 0, 0, 0};
        memcpy((void *)(uintptr_t)a0, info, sizeof(info));
        return 0;
    }
    case SYS_HEALTH: {
        if (!guest_range_ok(a0, sizeof(uint64_t) * 14)) return SILVER_SYSCALL_ERROR;
        long pages = sysconf(_SC_PHYS_PAGES);
        long avail = sysconf(_SC_AVPHYS_PAGES);
        uint64_t info[14] = {
            1, sizeof(uint64_t) * 14,
            pages > 0 ? (uint64_t)pages : 0,
            avail > 0 ? (uint64_t)avail : 0,
            1, 0, 0, 0, 0, 0, 0, 0, 0,
            (now_ns() - start_ns) / 10000000ULL,
        };
        memcpy((void *)(uintptr_t)a0, info, sizeof(info));
        return 0;
    }
    case SYS_REGISTER: {
        char name[IPC_NAME_MAX];
        if (read_guest_cstr(a0, name, sizeof(name)) < 0) return IPC_SYSCALL_ERROR;
        if (name[0] == '\0') return IPC_SYSCALL_ERROR;
        return ipc_register_name(name) == 0 ? 0 : IPC_SYSCALL_ERROR;
    }
    case SYS_UNREGISTER: {
        ipc_ensure_self();
        struct ipc_task *task = ipc_find_pid((uint64_t)getpid());
        if (task) memset(task->name, 0, sizeof(task->name));
        return 0;
    }
    case SYS_LOOKUP: {
        char name[IPC_NAME_MAX];
        if (read_guest_cstr(a0, name, sizeof(name)) < 0) return IPC_SYSCALL_ERROR;
        return ipc_lookup_name(name);
    }
    case SYS_SEND:
    case 65: { /* SYS_TRY_SEND */
        if (!guest_range_ok(a1, sizeof(struct ipc_message))) return IPC_SYSCALL_ERROR;
        struct ipc_message msg;
        memcpy(&msg, (const void *)(uintptr_t)a1, sizeof(msg));
        return ipc_send_message(a0, &msg);
    }
    case SYS_RECEIVE:
        if (!guest_range_ok(a0, sizeof(struct ipc_message))) return IPC_SYSCALL_ERROR;
        return ipc_receive_message(a0, a1);
    case SYS_TASK_LIST: {
        if (a1 == 0) return 0;
        uint64_t info[64 * 4];
        uint64_t count = 0;
        if (ipc_state) {
            for (int i = 0; i < IPC_MAX_TASKS && count < 64 && count < a1; i++) {
                struct ipc_task *task = &ipc_state->tasks[i];
                if (task->pid == 0 || !ipc_task_alive(task->pid)) continue;
                info[count * 4 + 0] = task->pid;
                info[count * 4 + 1] = 1; /* live */
                info[count * 4 + 2] = task->program;
                info[count * 4 + 3] = task->argument;
                count++;
            }
        }
        if (count == 0) return 0;
        uint64_t bytes = count * 4 * sizeof(uint64_t);
        if (!guest_range_ok(a0, bytes)) return IPC_SYSCALL_ERROR;
        memcpy((void *)(uintptr_t)a0, info, (size_t)bytes);
        return count;
    }
    case SYS_HOST_DISPLAY_MAP: {
        /* Map the APK host's shared display+input device into a fixed low
           guest-visible VA. The file lives in the app sandbox at
           $SKERNEL_ROOT/dev/display; Android's SurfaceView maps the same
           pages, so frames and touch events cross without filesystem I/O. */
        static uint64_t mapped = 0;
        if (mapped) return mapped;
        const char *root = getenv("SKERNEL_ROOT");
        if (!root || !root[0]) return SILVER_SYSCALL_ERROR;
        char path[1400];
        if (snprintf(path, sizeof(path), "%s/dev/display", root) >= (int)sizeof(path))
            return SILVER_SYSCALL_ERROR;
        int fd = open(path, O_RDWR);
        if (fd < 0) return SILVER_SYSCALL_ERROR;
        struct stat st;
        if (fstat(fd, &st) != 0 || st.st_size < 0x81000) {
            close(fd);
            return SILVER_SYSCALL_ERROR;
        }
        void *va = mmap((void *)(uintptr_t)0x70000000ULL, 0x100000,
                        PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED_NOREPLACE,
                        fd, 0);
        close(fd);
        if (va == MAP_FAILED) return SILVER_SYSCALL_ERROR;
        mapped = (uint64_t)(uintptr_t)va;
        return mapped;
    }
    case SYS_HOST_GPU_INFO: {
        if (a1 == 0 || a1 > 512) return SILVER_SYSCALL_ERROR;
        char tmp[512];
        int n = sk_host_gpu_info(tmp, sizeof(tmp));
        if (n < 0) return SILVER_SYSCALL_ERROR;
        if ((uint64_t)n > a1) n = (int)a1;
        if (n > 0 && !guest_range_ok(a0, (uint64_t)n)) return SILVER_SYSCALL_ERROR;
        if (n > 0) memcpy((void *)(uintptr_t)a0, tmp, (size_t)n);
        return (uint64_t)n;
    }
    case SYS_HOST_GPU_CLEAR: {
        uint32_t out = 0;
        if (sk_host_gpu_clear((uint32_t)a0, &out) != 0) return SILVER_SYSCALL_ERROR;
        return (uint64_t)out;
    }
    case SYS_HOST_DRIVER_INFO: {
        if (a1 == 0 || a1 > 256) return SILVER_SYSCALL_ERROR;
        char tmp[256];
        int n = sk_host_driver_info(tmp, sizeof(tmp));
        if (n < 0) return SILVER_SYSCALL_ERROR;
        if ((uint64_t)n > a1) n = (int)a1;
        if (n > 0 && !guest_range_ok(a0, (uint64_t)n)) return SILVER_SYSCALL_ERROR;
        if (n > 0) memcpy((void *)(uintptr_t)a0, tmp, (size_t)n);
        return (uint64_t)n;
    }
    case SYS_SPAWN_LINUX_PATH: {
        char path[400];
        if (read_guest_cstr(a0, path, sizeof(path)) < 0) return SILVER_SYSCALL_ERROR;
        return spawn_linux(path, "", 0);
    }
    case SYS_SPAWN_LINUX_ARGS: {
        char path[400];
        if (read_guest_cstr(a0, path, sizeof(path)) < 0) return SILVER_SYSCALL_ERROR;
        if (a2 > 512) return SILVER_SYSCALL_ERROR;
        char packed[513];
        if (a2 > 0 && !guest_range_ok(a1, a2)) return SILVER_SYSCALL_ERROR;
        if (a2 > 0) memcpy(packed, (const void *)(uintptr_t)a1, (size_t)a2);
        packed[a2] = '\0';
        return spawn_linux(path, packed, (size_t)a2);
    }
    case SYS_SPAWN_PATH: {
        char guest[SILVER_PATH_MAX], host[1400];
        if (guest_path_to_host(a0, guest, host, sizeof(host)) < 0)
            return SILVER_SYSCALL_ERROR;
        return spawn_image(host, 0, 0, "", sc);
    }
    case SYS_SPAWN:
        return spawn_program(a0, a1, "", sc);
    case SYS_SPAWN_ARGS:
    case SYS_SPAWN_ARGS_CONSOLE: {
        char args[193];
        if (a3 > 192) return SILVER_SYSCALL_ERROR;
        if (a3 > 0 && !guest_range_ok(a2, a3)) return SILVER_SYSCALL_ERROR;
        if (a3 > 0) memcpy(args, (const void *)(uintptr_t)a2, (size_t)a3);
        args[a3] = '\0';
        return spawn_program(a0, a1, args, sc);
    }
    case SYS_ARGS: {
        size_t len = strlen(guest_args);
        if (len > a1) return SILVER_SYSCALL_ERROR;
        if (len > 0 && !guest_range_ok(a0, len)) return SILVER_SYSCALL_ERROR;
        if (len > 0) memcpy((void *)(uintptr_t)a0, guest_args, len);
        return (uint64_t)len;
    }
    case SYS_WAIT:
    case SYS_WAIT_EVENT:
        return wait_child(a0);
    case SYS_CAP_GET_TASK_ID:
        /* In the native host a capability id is the child pid, which is also
           the task id clients use for IPC and task_alive. */
        return a0;
    case SYS_CAP_GRANT:
        /* The app sandbox has no kernel capability table to split; silverd
           still calls the protocol step, so accept it. */
        return 0;
    case SYS_DRIVER_BOUND:
        /* Howler (program 4) is bound so silverd starts the real UART driver
           asset; that driver queries SYS_UART_INFO, finds no PL011 on the
           app host and exits STATUS_NOT_APPLICABLE, which parks it cleanly.
           The virtio-net driver (program 12) is bound because libskernel
           emulates the modern virtio-net function below. */
        if (a0 == 4) return 1;
        if (a0 == 12) return sk_net_enabled ? 1 : 0;
        return 0;
    case SYS_UART_INFO:
        /* No PL011/GENI/NS16550 console range is exposed to the guest; the
           runtime console is the app process's own stdin/stdout pipe. */
        return SILVER_SYSCALL_ERROR;
    case SYS_ALLOC_DMA: {
        if (!sk_net_enabled || a0 == 0 || a0 > 1024 * 1024) {
            sc->regs[1] = 0;
            return SILVER_SYSCALL_ERROR;
        }
        uint64_t rounded = (a0 + 4095ULL) & ~4095ULL;
        if (rounded > SK_DMA_SIZE) {
            sc->regs[1] = 0;
            return SILVER_SYSCALL_ERROR;
        }
        struct sk_net_ctrl *c = sk_ctrl();
        uint32_t off = __atomic_fetch_add(&c->dma_next, (uint32_t)rounded, __ATOMIC_RELAXED);
        if ((uint64_t)off + rounded > SK_DMA_SIZE) {
            sc->regs[1] = 0;
            return SILVER_SYSCALL_ERROR;
        }
        uint64_t vaddr = SK_DMA_VA + off;
        memset((void *)(uintptr_t)vaddr, 0, (size_t)rounded);
        sc->regs[1] = SK_DMA_PHYS_BASE + off;
        return vaddr;
    }
    case SYS_MAP_PHYS:
    case SYS_MAP_PHYS_NC: {
        if (!sk_net_enabled) return SILVER_SYSCALL_ERROR;
        if (a0 >= SK_DMA_PHYS_BASE && a0 < SK_DMA_PHYS_BASE + SK_DMA_SIZE) {
            uint64_t off = a0 - SK_DMA_PHYS_BASE;
            if (off + a1 > SK_DMA_SIZE) return SILVER_SYSCALL_ERROR;
            return SK_DMA_VA + off;
        }
        if (a0 == SK_BAR_PHYS && a1 <= SK_BAR_SIZE) return SK_BAR_VA;
        return SILVER_SYSCALL_ERROR;
    }
    case SYS_MMIO_CLAIM:
        if (!sk_net_enabled || a0 != SK_BAR_PHYS || a1 > SK_BAR_SIZE) return SILVER_SYSCALL_ERROR;
        return 0;
    case SYS_MMIO_GRANT:
    case SYS_DMA_GRANT_SELF:
        return 0;
    case SYS_RANDOM: {
        if (a1 == 0) return 0;
        if (!guest_range_ok(a0, a1)) return SILVER_SYSCALL_ERROR;
        uint8_t *dst = (uint8_t *)(uintptr_t)a0;
        size_t want = (size_t)a1;
        ssize_t got = getrandom(dst, want, 0);
        if (got == (ssize_t)want) return (uint64_t)want;
        uint64_t x = now_ns() ^ ((uint64_t)getpid() << 32) ^ (uint64_t)start_ns;
        for (size_t i = 0; i < want; i++) {
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            dst[i] = (uint8_t)x;
        }
        return (uint64_t)want;
    }
    case SYS_PCI_READ:
        if (!sk_net_enabled) return SILVER_SYSCALL_ERROR;
        return sk_pci_read32(sk_ctrl(), a0);
    case SYS_PCI_WRITE:
        if (!sk_net_enabled) return SILVER_SYSCALL_ERROR;
        sk_pci_write32(sk_ctrl(), a0, (uint32_t)a1);
        return 0;
    case SYS_CONSOLE_SET:
        return 0;
    case SYS_TASK_ALIVE:
        return ipc_task_alive(a0) ? 1 : 0;
    case SYS_KILL: {
        if (a0 == 0 || a0 > 0x7fffffffULL) return SILVER_SYSCALL_ERROR;
        pid_t pid = (pid_t)a0;
        if (!child_known(pid)) return SILVER_SYSCALL_ERROR;
        return kill(pid, SIGKILL) == 0 ? 0 : SILVER_SYSCALL_ERROR;
    }
    case SYS_FS_OPEN: {
        if ((a1 & ~3ULL) != 0 || ((a1 & 2ULL) != 0 && (a1 & 1ULL) == 0))
            return SILVER_SYSCALL_ERROR;
        char guest[SILVER_PATH_MAX], host[1400];
        if (guest_path_to_host(a0, guest, host, sizeof(host)) < 0) return SILVER_SYSCALL_ERROR;
        struct stat st;
        if (stat(host, &st) == 0 && S_ISDIR(st.st_mode)) return SILVER_SYSCALL_ERROR;
        int oflags = (a1 & 1ULL) ? O_RDWR : O_RDONLY;
        if (a1 & 2ULL) oflags |= O_APPEND;
        int fd = open(host, oflags | O_CLOEXEC);
        if (fd < 0) return SILVER_SYSCALL_ERROR;
        return (uint64_t)fd;
    }
    case SYS_FS_CLOSE: {
        if (a0 < 3 || a0 > 0x7fffffffULL) return SILVER_SYSCALL_ERROR;
        return close((int)a0) == 0 ? 0 : SILVER_SYSCALL_ERROR;
    }
    case SYS_FS_READ: {
        if (a0 < 3 || a0 > 0x7fffffffULL || a2 > (16ULL << 20)) return SILVER_SYSCALL_ERROR;
        if (a2 == 0) return 0;
        if (!guest_range_ok(a1, a2)) return SILVER_SYSCALL_ERROR;
        ssize_t n = read((int)a0, (void *)(uintptr_t)a1, (size_t)a2);
        return n < 0 ? SILVER_SYSCALL_ERROR : (uint64_t)n;
    }
    case SYS_FS_WRITE: {
        if (a0 < 3 || a0 > 0x7fffffffULL || a2 > (16ULL << 20)) return SILVER_SYSCALL_ERROR;
        if (a2 == 0) return 0;
        if (!guest_range_ok(a1, a2)) return SILVER_SYSCALL_ERROR;
        ssize_t n = write((int)a0, (const void *)(uintptr_t)a1, (size_t)a2);
        return n < 0 ? SILVER_SYSCALL_ERROR : (uint64_t)n;
    }
    case SYS_FS_CREATE: {
        char guest[SILVER_PATH_MAX], host[1400];
        if (guest_path_to_host(a0, guest, host, sizeof(host)) < 0) return SILVER_SYSCALL_ERROR;
        if (strcmp(guest, "/") == 0) return SILVER_SYSCALL_ERROR;
        int fd = open(host, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
        if (fd < 0) return SILVER_SYSCALL_ERROR;
        close(fd);
        return 0;
    }
    case SYS_FS_MKDIR: {
        char guest[SILVER_PATH_MAX], host[1400];
        if (guest_path_to_host(a0, guest, host, sizeof(host)) < 0) return SILVER_SYSCALL_ERROR;
        return mkdir(host, 0755) == 0 ? 0 : SILVER_SYSCALL_ERROR;
    }
    case SYS_FS_UNLINK: {
        char guest[SILVER_PATH_MAX], host[1400];
        if (guest_path_to_host(a0, guest, host, sizeof(host)) < 0) return SILVER_SYSCALL_ERROR;
        if (strcmp(guest, "/") == 0) return SILVER_SYSCALL_ERROR;
        return unlink(host) == 0 ? 0 : SILVER_SYSCALL_ERROR;
    }
    case SYS_FS_RMDIR: {
        char guest[SILVER_PATH_MAX], host[1400];
        if (guest_path_to_host(a0, guest, host, sizeof(host)) < 0) return SILVER_SYSCALL_ERROR;
        if (strcmp(guest, "/") == 0) return SILVER_SYSCALL_ERROR;
        return rmdir(host) == 0 ? 0 : SILVER_SYSCALL_ERROR;
    }
    case SYS_FS_RENAME:
    case SYS_FS_REPLACE: {
        char gsrc[SILVER_PATH_MAX], hsrc[1400];
        char gdst[SILVER_PATH_MAX], hdst[1400];
        if (guest_path_to_host(a0, gsrc, hsrc, sizeof(hsrc)) < 0) return SILVER_SYSCALL_ERROR;
        if (guest_path_to_host(a1, gdst, hdst, sizeof(hdst)) < 0) return SILVER_SYSCALL_ERROR;
        if (strcmp(gsrc, "/") == 0 || strcmp(gdst, "/") == 0) return SILVER_SYSCALL_ERROR;
        if (strcmp(gsrc, gdst) == 0) return nr == SYS_FS_REPLACE ? 0 : SILVER_SYSCALL_ERROR;
        struct stat src_st, dst_st;
        if (lstat(hsrc, &src_st) != 0) return SILVER_SYSCALL_ERROR;
        if (lstat(hdst, &dst_st) == 0) {
            if (nr == SYS_FS_RENAME) return SILVER_SYSCALL_ERROR;
            if (!S_ISREG(dst_st.st_mode)) return SILVER_SYSCALL_ERROR;
        }
        return rename(hsrc, hdst) == 0 ? 0 : SILVER_SYSCALL_ERROR;
    }
    case SYS_FS_READ_DIR: {
        char guest[SILVER_PATH_MAX], host[1400];
        if (guest_path_to_host(a0, guest, host, sizeof(host)) < 0) return SILVER_SYSCALL_ERROR;
        uint64_t capacity = a2 > 64 ? 64 : a2;
        if (capacity == 0) return 0;
        struct stat st;
        if (stat(host, &st) != 0 || !S_ISDIR(st.st_mode)) return SILVER_SYSCALL_ERROR;
        DIR *dir = opendir(host);
        if (!dir) return SILVER_SYSCALL_ERROR;
        struct silver_dir_entry *entries =
            calloc((size_t)capacity, sizeof(struct silver_dir_entry));
        if (!entries) {
            closedir(dir);
            return SILVER_SYSCALL_ERROR;
        }
        uint64_t count = 0;
        struct dirent *ent;
        while (count < capacity && (ent = readdir(dir)) != NULL) {
            if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) continue;
            size_t len = strlen(ent->d_name);
            if (len > 255) len = 255;
            struct silver_dir_entry *de = &entries[count];
            memcpy(de->name, ent->d_name, len);
            de->name_len = len;
            if (ent->d_type == DT_DIR) {
                de->kind = 2;
            } else if (ent->d_type == DT_REG) {
                de->kind = 1;
            } else if (ent->d_type == DT_UNKNOWN) {
                char child[2048];
                struct stat cst;
                if (snprintf(child, sizeof(child), "%s/%s", host, ent->d_name) <
                        (int)sizeof(child) &&
                    lstat(child, &cst) == 0 && S_ISDIR(cst.st_mode)) {
                    de->kind = 2;
                } else {
                    de->kind = 1;
                }
            } else {
                de->kind = 1;
            }
            count++;
        }
        closedir(dir);
        if (count == 0) {
            free(entries);
            return 0;
        }
        uint64_t bytes = count * sizeof(struct silver_dir_entry);
        if (!guest_range_ok(a1, bytes)) {
            free(entries);
            return SILVER_SYSCALL_ERROR;
        }
        memcpy((void *)(uintptr_t)a1, entries, (size_t)bytes);
        free(entries);
        return count;
    }
    case SYS_CHDIR: {
        char raw[SILVER_PATH_MAX], norm[SILVER_PATH_MAX], host[1400];
        if (read_guest_cstr(a0, raw, sizeof(raw)) < 0) return SILVER_SYSCALL_ERROR;
        if (normalize_guest_path(raw, norm, sizeof(norm)) < 0) return SILVER_SYSCALL_ERROR;
        if (snprintf(host, sizeof(host), "%s%s", host_root, norm) >= (int)sizeof(host))
            return SILVER_SYSCALL_ERROR;
        struct stat st;
        if (stat(host, &st) != 0 || !S_ISDIR(st.st_mode)) return SILVER_SYSCALL_ERROR;
        snprintf(guest_cwd, sizeof(guest_cwd), "%s", norm);
        return 0;
    }
    case SYS_GETCWD: {
        size_t len = strlen(guest_cwd);
        if (len > a1 || !guest_range_ok(a0, len)) return SILVER_SYSCALL_ERROR;
        memcpy((void *)(uintptr_t)a0, guest_cwd, len);
        return (uint64_t)len;
    }
    case SYS_FS_USAGE: {
        char guest[SILVER_PATH_MAX], host[1400];
        if (guest_path_to_host(a0, guest, host, sizeof(host)) < 0) return SILVER_SYSCALL_ERROR;
        if (!guest_range_ok(a1, sizeof(struct silver_fs_usage))) return SILVER_SYSCALL_ERROR;
        struct silver_fs_usage usage;
        memset(&usage, 0, sizeof(usage));
        if (fs_usage_walk(host, 0, &usage) != 0) return SILVER_SYSCALL_ERROR;
        usage.blocks = usage.data_blocks + usage.metadata_blocks;
        memcpy((void *)(uintptr_t)a1, &usage, sizeof(usage));
        return 0;
    }
    case SYS_PLATFORM_INFO: {
        static const char fallback[] = "Android host / SilverAPK native";
        const char *env = getenv("SKERNEL_PLATFORM");
        const char *name = (env && env[0]) ? env : fallback;
        uint64_t cap = a1;
        if (!guest_range_ok(a0, 1)) return SILVER_SYSCALL_ERROR;
        uint64_t len = strlen(name);
        if (len > 240) len = 240;
        if (len > cap) len = cap;
        memcpy((void *)(uintptr_t)a0, name, (size_t)len);
        return len;
    }
    case SYS_EXIT:
        ipc_remove_self();
        _exit((int)(a0 & 0xff));
        return 0;
    default:
        break;
    }

    char msg[128];
    int n = snprintf(msg, sizeof(msg),
                     "\n[skernel] unhandled Silver syscall %llu pc=%llx "
                     "a0=%llx a1=%llx a2=%llx\n",
                     (unsigned long long)nr, (unsigned long long)sc->pc,
                     (unsigned long long)a0, (unsigned long long)a1,
                     (unsigned long long)a2);
    if (n > 0) raw_write_all(2, msg, (size_t)n);
    return SILVER_SYSCALL_ERROR;
}

static void sigsys_handler(int sig, siginfo_t *info, void *ctx) {
    (void)sig;
    (void)info;
    ucontext_t *uc = (ucontext_t *)ctx;
    struct sigcontext *sc = &uc->uc_mcontext;

    /* The seccomp SIGSYS ucontext already resumes after the 4-byte SVC
       instruction; only the return register needs publishing. */
    sc->regs[0] = handle_silver_syscall(sc);
}

static int install_guest_trap(void) {
    struct sock_filter filter[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 (uint32_t)offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        /* instruction_pointer is at offset 8; high 32 bits at offset 12. */
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 (uint32_t)offsetof(struct seccomp_data, instruction_pointer) + 4),
        /* Guest region has high32 == 0; runtime/Bionic is high VA. */
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog prog = {
        .len = (unsigned short)(sizeof(filter) / sizeof(filter[0])),
        .filter = filter,
    };

    stack_t alt;
    void *mem = mmap(NULL, 131072, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (mem == MAP_FAILED) return -1;
    alt.ss_sp = mem;
    alt.ss_size = 131072;
    alt.ss_flags = 0;
    if (sigaltstack(&alt, NULL) != 0) return -1;

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = sigsys_handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);
    if (sigaction(SIGSYS, &sa, NULL) != 0) return -1;

    struct sigaction segv;
    memset(&segv, 0, sizeof(segv));
    segv.sa_sigaction = sigsegv_handler;
    segv.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&segv.sa_mask);
    if (sigaction(SIGSEGV, &segv, NULL) != 0) return -1;

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) return -1;
    if (syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, 0, &prog) != 0) {
        /* Older kernels expose the same operation through prctl. */
        if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog) != 0) return -1;
    }
    return 0;
}

static int load_guest(const char *path, uint64_t *entry_out, uint64_t *sp_out) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) {
        perror("open guest");
        return -1;
    }
    Elf64_Ehdr eh;
    if (pread(fd, &eh, sizeof(eh), 0) != (ssize_t)sizeof(eh)) {
        fprintf(stderr, "skernel: short ELF header\n");
        close(fd);
        return -1;
    }
    if (memcmp(eh.e_ident, ELFMAG, SELFMAG) != 0 || eh.e_ident[EI_CLASS] != ELFCLASS64 ||
        eh.e_machine != EM_AARCH64 || eh.e_type != ET_EXEC) {
        fprintf(stderr, "skernel: expected static AArch64 ET_EXEC ELF\n");
        close(fd);
        return -1;
    }

    char *phbuf = calloc(eh.e_phnum, eh.e_phentsize);
    if (!phbuf) {
        close(fd);
        return -1;
    }
    if (pread(fd, phbuf, (size_t)eh.e_phentsize * eh.e_phnum, (off_t)eh.e_phoff) !=
        (ssize_t)(eh.e_phentsize * eh.e_phnum)) {
        fprintf(stderr, "skernel: short program headers\n");
        free(phbuf);
        close(fd);
        return -1;
    }

    guest_map_lo = ~0ULL;
    guest_map_hi = 0;
    for (int i = 0; i < eh.e_phnum; i++) {
        const Elf64_Phdr *ph = (const Elf64_Phdr *)(phbuf + (size_t)i * eh.e_phentsize);
        if (ph->p_type != PT_LOAD || ph->p_memsz == 0) continue;
        uint64_t lo = ph->p_vaddr & ~(SILVER_PAGE - 1);
        uint64_t end = ph->p_vaddr + ph->p_memsz;
        uint64_t hi = (end + SILVER_PAGE - 1) & ~(SILVER_PAGE - 1);
        uint64_t span = hi - lo;
        /* Keep the whole guest inside the low-VA bridge window. */
        if (lo < 0x40000000ULL || hi > 0x50000000ULL) {
            fprintf(stderr, "skernel: segment outside guest window: %llx..%llx\n",
                    (unsigned long long)lo, (unsigned long long)hi);
            free(phbuf);
            close(fd);
            return -1;
        }
        if (lo < guest_map_lo) guest_map_lo = lo;
        if (hi > guest_map_hi) guest_map_hi = hi;
        void *map = mmap((void *)(uintptr_t)lo, (size_t)span,
                         PROT_READ | PROT_WRITE,
                         MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
        if (map == MAP_FAILED) {
            perror("mmap guest segment");
            free(phbuf);
            close(fd);
            return -1;
        }
        if (ph->p_filesz) {
            if (pread(fd, map, (size_t)ph->p_filesz, (off_t)ph->p_offset) !=
                (ssize_t)ph->p_filesz) {
                fprintf(stderr, "skernel: short segment read\n");
                free(phbuf);
                close(fd);
                return -1;
            }
        }
        int prot = 0;
        if (ph->p_flags & PF_R) prot |= PROT_READ;
        if (ph->p_flags & PF_W) prot |= PROT_WRITE;
        if (ph->p_flags & PF_X) prot |= PROT_EXEC;
        if (mprotect(map, (size_t)span, prot) != 0) {
            perror("mprotect guest segment");
            free(phbuf);
            close(fd);
            return -1;
        }
    }
    free(phbuf);
    close(fd);

    /* Give the guest its own low-VA stack so runtime/Bionic stack use does
       not collide with later syscall delivery. */
    uint64_t stack_base = SILVER_GUEST_STACK_BASE;
    uint64_t stack_size = SILVER_GUEST_STACK_SIZE;
    void *stack = mmap((void *)(uintptr_t)stack_base, (size_t)stack_size,
                       PROT_READ | PROT_WRITE,
                       MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
    if (stack == MAP_FAILED) {
        perror("mmap guest stack");
        return -1;
    }
    *entry_out = eh.e_entry;
    *sp_out = (stack_base + stack_size - 16) & ~0xFULL;
    return 0;
}

__attribute__((noreturn))
static void enter_guest(uint64_t entry, uint64_t sp, uint64_t arg, uint64_t lr) {
    __asm__ volatile(
        "mov x30, %3\n"
        "mov sp, %1\n"
        "mov x0, %2\n"
        "br %0\n"
        :
        : "r"(entry), "r"(sp), "r"(arg), "r"(lr)
        : "x0", "x30", "memory");
    __builtin_unreachable();
}

static void guest_returned(void) {
    fprintf(stderr, "skernel: guest returned from entry\n");
    _exit(0);
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: %s <silver-elf> [arg]\n", argv[0]);
        return 2;
    }
    uint64_t arg = argc > 2 ? strtoull(argv[2], NULL, 0) : 0;
    uint64_t entry = 0, sp = 0;
    start_ns = now_ns();
    init_vfs_root();
    ipc_state = mmap(NULL, sizeof(struct ipc_state), PROT_READ | PROT_WRITE,
                     MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (ipc_state == MAP_FAILED) ipc_state = NULL;
    if (ipc_state) {
        memset(ipc_state, 0, sizeof(*ipc_state));
        ipc_ensure_self();
        ipc_set_self_program(program_id_for_path(argv[1]), arg);
    }
    if (sk_shared_setup() != 0) {
        fprintf(stderr, "skernel: shared net bridge setup failed\n");
    } else {
        pid_t emu = fork();
        if (emu == 0) {
            sk_emulator_main();
            _exit(0);
        }
        if (emu > 0) sk_net_enabled = 1;
        else fprintf(stderr, "skernel: net bridge fork failed: %s\n", strerror(errno));
    }
    if (load_guest(argv[1], &entry, &sp) != 0) return 1;
    if (install_guest_trap() != 0) {
        perror("install seccomp trap");
        return 1;
    }
    enter_guest(entry, sp, arg, (uint64_t)(uintptr_t)&guest_returned);
}
