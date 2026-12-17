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
#define SYS_PLATFORM_INFO 109
#define SYS_KLOG 110
#define SYS_UART_INFO 111
#define SYS_SPAWN_LINUX_ARGS 116
#define SYS_DRIVER_BOUND 104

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
           No other hardware driver is bound in the app sandbox. */
        return a0 == 4 ? 1 : 0;
    case SYS_UART_INFO:
        /* No PL011/GENI/NS16550 console range is exposed to the guest; the
           runtime console is the app process's own stdin/stdout pipe. */
        return SILVER_SYSCALL_ERROR;
    case SYS_PCI_READ:
    case SYS_PCI_WRITE:
        /* No PCIe ECAM window is mapped in the app sandbox, so the native
           virtio-net driver's probe sees an empty bus and exits
           STATUS_NOT_APPLICABLE instead of retrying forever. */
        return SILVER_SYSCALL_ERROR;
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
        static const char name[] = "Android host / SilverAPK native";
        uint64_t cap = a1;
        if (!guest_range_ok(a0, 1)) return SILVER_SYSCALL_ERROR;
        uint64_t len = sizeof(name) - 1;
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
    if (load_guest(argv[1], &entry, &sp) != 0) return 1;
    if (install_guest_trap() != 0) {
        perror("install seccomp trap");
        return 1;
    }
    enter_guest(entry, sp, arg, (uint64_t)(uintptr_t)&guest_returned);
}
