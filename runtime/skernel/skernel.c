/*
 * skernel — native Silver userspace bridge for SilverAPK.
 *
 * Loads an unmodified static Silver ELF into a dedicated low-VA region and
 * traps its Silver `svc #0` calls with a seccomp filter keyed on the
 * instruction pointer.  Runtime code and Bionic live in high VA, so their
 * Linux syscalls are allowed by the same filter.  This is the no-VM path for
 * running WerewolfOS/Silver userland inside an Android app.
 *
 * Milestone 0 handles the console/lifecycle calls needed by native probes
 * (print, klog, sleep, exit, uptime, platform info, whoami) and reports any
 * unhandled Silver syscall instead of guessing.
 */
#define _GNU_SOURCE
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
#define SYS_EXIT 15
#define SYS_UNREGISTER 16
#define SYS_READ 19
#define SYS_UPTIME 20
#define SYS_MEMINFO 21
#define SYS_TASK_LIST 22
#define SYS_FS_OPEN 27
#define SYS_FS_CLOSE 31
#define SYS_FS_USAGE 88
#define SYS_MEMINFO_V2 85
#define SYS_HEALTH 86
#define SYS_PLATFORM_INFO 109
#define SYS_KLOG 110

static uint64_t start_ns;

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

static uint64_t handle_silver_syscall(struct sigcontext *sc) {
    uint64_t nr = sc->regs[8];
    uint64_t a0 = sc->regs[0];
    uint64_t a1 = sc->regs[1];
    uint64_t a2 = sc->regs[2];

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
        long page = sysconf(_SC_PAGESIZE);
        long pages = sysconf(_SC_PHYS_PAGES);
        long avail = sysconf(_SC_AVPHYS_PAGES);
        uint64_t info[14] = {
            1, sizeof(uint64_t) * 14,
            pages > 0 ? (uint64_t)pages : 0,
            avail > 0 ? (uint64_t)avail : 0,
            1, 0, 0, 0, 0, 0, 0, 0, 0,
            (now_ns() - start_ns) / 10000000ULL,
        };
        (void)page;
        memcpy((void *)(uintptr_t)a0, info, sizeof(info));
        return 0;
    }
    case SYS_REGISTER:
    case SYS_UNREGISTER:
        /* Single-process guest runtime: names are not needed until process
           hosting lands, but report registration success as the shell expects. */
        return 0;
    case SYS_LOOKUP:
        return 0;
    case SYS_TASK_LIST:
        return 0;
    case SYS_RECEIVE:
        return ~1ULL; /* SYSCALL_TIMEOUT */
    case SYS_FS_OPEN:
    case SYS_FS_CLOSE:
    case SYS_FS_USAGE:
        return SILVER_SYSCALL_ERROR;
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
    /* The guest's loop can retry; returning the documented error avoids
       inventing success for a missing service. */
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
    void *mem = mmap(NULL, 65536, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (mem == MAP_FAILED) return -1;
    alt.ss_sp = mem;
    alt.ss_size = 65536;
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
    uint64_t stack_base = 0x60000000ULL;
    uint64_t stack_size = 2ULL * 1024 * 1024;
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
    if (load_guest(argv[1], &entry, &sp) != 0) return 1;
    if (install_guest_trap() != 0) {
        perror("install seccomp trap");
        return 1;
    }
    enter_guest(entry, sp, arg, (uint64_t)(uintptr_t)&guest_returned);
}
