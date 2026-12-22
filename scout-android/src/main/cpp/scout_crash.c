// Scout in-process native crash handler. On a fatal signal it writes a crash report (signal,
// registers, unwound PC frames) to disk, plus a separate file of loaded binary images (with ELF
// build-ids, captured at install time — dl_iterate_phdr is not async-signal-safe). Both are read &
// emitted as a `native_crash` on the next launch, giving the backend what it needs to symbolicate.

#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <fcntl.h>
#include <stdlib.h>
#include <unwind.h>
#include <jni.h>
#include <link.h>
#include <elf.h>
#include <ucontext.h>
#include <sys/syscall.h>
#include <dirent.h>
#include <time.h>
#include <sys/prctl.h>

#ifndef SIGEV_THREAD_ID
#define SIGEV_THREAD_ID 4
#endif
#ifndef sigev_notify_thread_id
#define sigev_notify_thread_id _sigev_un._tid
#endif

#define SCOUT_NUM_SIGNALS 6
#define SCOUT_MAX_FRAMES 64

static char g_crash_path[1024];
static char g_images_path[1024];
static char g_images_tmp_path[1040];
static struct sigaction g_old[SCOUT_NUM_SIGNALS];
static const int g_signals[SCOUT_NUM_SIGNALS] = {SIGSEGV, SIGABRT, SIGBUS, SIGFPE, SIGILL, SIGTRAP};
static volatile sig_atomic_t g_handling = 0;
// CLOCK_MONOTONIC seconds when the handler started, for nativeIsHandling.
static volatile long g_handling_since = 0;
// A chained handler that recovers (the process lives on) must not leave the ANR watchdog silenced.
#define SCOUT_HANDLING_MAX_SECONDS 10

static long scout_monotonic_seconds(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return (long) ts.tv_sec;
}
static volatile sig_atomic_t g_crash_sig = 0;
static struct sigaction g_old_alarm;

static const char *scout_signal_name(int sig) {
    switch (sig) {
        case SIGSEGV: return "SIGSEGV";
        case SIGABRT: return "SIGABRT";
        case SIGBUS:  return "SIGBUS";
        case SIGFPE:  return "SIGFPE";
        case SIGILL:  return "SIGILL";
        case SIGTRAP: return "SIGTRAP";
        default:      return "UNKNOWN";
    }
}

// ---- backtrace ----
struct scout_bt_state { int fd; int count; };

static _Unwind_Reason_Code scout_unwind_cb(struct _Unwind_Context *ctx, void *arg) {
    struct scout_bt_state *st = (struct scout_bt_state *) arg;
    uintptr_t pc = _Unwind_GetIP(ctx);
    if (pc != 0) {
        char line[64];
        int n = snprintf(line, sizeof(line), "#%02d pc 0x%lx\n", st->count, (unsigned long) pc);
        if (n > 0) { ssize_t w = write(st->fd, line, (size_t) n); (void) w; }
        st->count++;
        if (st->count >= SCOUT_MAX_FRAMES) return _URC_END_OF_STACK;
    }
    return _URC_NO_REASON;
}

// ---- registers (arch-specific): full GP set, written as space-separated name=0xval pairs ----
static void scout_wreg(int fd, const char *name, unsigned long val) {
    char b[48];
    int n = snprintf(b, sizeof(b), "%s=0x%lx ", name, val);
    if (n > 0) { ssize_t w = write(fd, b, (size_t) n); (void) w; }
}

static void scout_write_registers(int fd, void *uc_void) {
    if (!uc_void) return;
    ucontext_t *uc = (ucontext_t *) uc_void;
    ssize_t w = write(fd, "registers ", 10); (void) w;
#if defined(__aarch64__)
    scout_wreg(fd, "pc", (unsigned long) uc->uc_mcontext.pc);
    scout_wreg(fd, "sp", (unsigned long) uc->uc_mcontext.sp);
    scout_wreg(fd, "lr", (unsigned long) uc->uc_mcontext.regs[30]);
    scout_wreg(fd, "fp", (unsigned long) uc->uc_mcontext.regs[29]);
    char xn[8];
    for (int i = 0; i <= 28; i++) {
        snprintf(xn, sizeof(xn), "x%d", i);
        scout_wreg(fd, xn, (unsigned long) uc->uc_mcontext.regs[i]);
    }
#elif defined(__x86_64__)
    greg_t *g = uc->uc_mcontext.gregs;
    scout_wreg(fd, "rip", (unsigned long) g[REG_RIP]); scout_wreg(fd, "rsp", (unsigned long) g[REG_RSP]);
    scout_wreg(fd, "rbp", (unsigned long) g[REG_RBP]); scout_wreg(fd, "rax", (unsigned long) g[REG_RAX]);
    scout_wreg(fd, "rbx", (unsigned long) g[REG_RBX]); scout_wreg(fd, "rcx", (unsigned long) g[REG_RCX]);
    scout_wreg(fd, "rdx", (unsigned long) g[REG_RDX]); scout_wreg(fd, "rsi", (unsigned long) g[REG_RSI]);
    scout_wreg(fd, "rdi", (unsigned long) g[REG_RDI]); scout_wreg(fd, "r8", (unsigned long) g[REG_R8]);
    scout_wreg(fd, "r9", (unsigned long) g[REG_R9]); scout_wreg(fd, "r10", (unsigned long) g[REG_R10]);
    scout_wreg(fd, "r11", (unsigned long) g[REG_R11]); scout_wreg(fd, "r12", (unsigned long) g[REG_R12]);
    scout_wreg(fd, "r13", (unsigned long) g[REG_R13]); scout_wreg(fd, "r14", (unsigned long) g[REG_R14]);
    scout_wreg(fd, "r15", (unsigned long) g[REG_R15]);
#elif defined(__arm__)
    scout_wreg(fd, "pc", (unsigned long) uc->uc_mcontext.arm_pc); scout_wreg(fd, "sp", (unsigned long) uc->uc_mcontext.arm_sp);
    scout_wreg(fd, "lr", (unsigned long) uc->uc_mcontext.arm_lr); scout_wreg(fd, "ip", (unsigned long) uc->uc_mcontext.arm_ip);
    scout_wreg(fd, "fp", (unsigned long) uc->uc_mcontext.arm_fp);
    scout_wreg(fd, "r0", (unsigned long) uc->uc_mcontext.arm_r0); scout_wreg(fd, "r1", (unsigned long) uc->uc_mcontext.arm_r1);
    scout_wreg(fd, "r2", (unsigned long) uc->uc_mcontext.arm_r2); scout_wreg(fd, "r3", (unsigned long) uc->uc_mcontext.arm_r3);
    scout_wreg(fd, "r4", (unsigned long) uc->uc_mcontext.arm_r4); scout_wreg(fd, "r5", (unsigned long) uc->uc_mcontext.arm_r5);
    scout_wreg(fd, "r6", (unsigned long) uc->uc_mcontext.arm_r6); scout_wreg(fd, "r7", (unsigned long) uc->uc_mcontext.arm_r7);
    scout_wreg(fd, "r8", (unsigned long) uc->uc_mcontext.arm_r8); scout_wreg(fd, "r9", (unsigned long) uc->uc_mcontext.arm_r9);
    scout_wreg(fd, "r10", (unsigned long) uc->uc_mcontext.arm_r10);
#elif defined(__i386__)
    greg_t *g = uc->uc_mcontext.gregs;
    scout_wreg(fd, "eip", (unsigned long) g[REG_EIP]); scout_wreg(fd, "esp", (unsigned long) g[REG_ESP]);
    scout_wreg(fd, "ebp", (unsigned long) g[REG_EBP]); scout_wreg(fd, "eax", (unsigned long) g[REG_EAX]);
    scout_wreg(fd, "ebx", (unsigned long) g[REG_EBX]); scout_wreg(fd, "ecx", (unsigned long) g[REG_ECX]);
    scout_wreg(fd, "edx", (unsigned long) g[REG_EDX]); scout_wreg(fd, "esi", (unsigned long) g[REG_ESI]);
    scout_wreg(fd, "edi", (unsigned long) g[REG_EDI]);
#endif
    w = write(fd, "\n", 1); (void) w;
}

// ---- thread count: count /proc/self/task entries (async-signal-safe via getdents64) ----
static int scout_thread_count(void) {
    int fd = open("/proc/self/task", O_RDONLY | O_DIRECTORY);
    if (fd < 0) return 0;
    int count = 0;
    char buf[4096];
    for (;;) {
        long nread = syscall(SYS_getdents64, fd, buf, sizeof(buf));
        if (nread <= 0) break;
        long pos = 0;
        while (pos < nread) {
            struct dirent64 *d = (struct dirent64 *) (buf + pos);
            if (d->d_name[0] != '.') count++; // task dirs are numeric; '.'/'..' skipped
            pos += d->d_reclen;
        }
    }
    close(fd);
    return count;
}

// ---- crashing thread: name and tid (prctl and gettid are syscalls, async-signal-safe) ----
static void scout_write_thread(int fd) {
    char name[17];
    memset(name, 0, sizeof(name));
    if (prctl(PR_GET_NAME, (unsigned long) name, 0, 0, 0) != 0) name[0] = '\0';
    for (int i = 0; name[i]; i++) if (name[i] == '\n' || name[i] == '\r') name[i] = ' ';
    char line[80];
    // "thread <tid> <pid> <name>": the main thread's tid is the pid.
    int n = snprintf(line, sizeof(line), "thread %d %d %s\n", (int) syscall(SYS_gettid), (int) getpid(), name);
    if (n > 0) { ssize_t w = write(fd, line, (size_t) n); (void) w; }
}

// ---- abort message: what android_set_abort_message stored (ART's "Thread suspension timed
// out", a libc FORTIFY failure, ...). Since Android 10 bionic keeps it in an anonymous mapping
// named "abort message", behind two magic words; debuggerd reads it the same way. Only plain
// reads of our own memory and of /proc/self/maps, so async-signal-safe. ----
#define SCOUT_ABORT_MAGIC1 0xb18e40886ac388f0ULL
#define SCOUT_ABORT_MAGIC2 0xc6dfba755a1de0b5ULL
#define SCOUT_ABORT_MAX 1024

static uintptr_t scout_parse_hex(const char *p, const char *end) {
    uintptr_t v = 0;
    for (; p < end; p++) {
        char c = *p;
        int d = (c >= '0' && c <= '9') ? c - '0' : (c >= 'a' && c <= 'f') ? c - 'a' + 10 : -1;
        if (d < 0) break;
        v = (v << 4) | (uintptr_t) d;
    }
    return v;
}

// Calls fn with each line of /proc/self/maps (without its newline) until fn returns 1.
typedef int (*scout_maps_line_fn)(const char *line, size_t len, void *ctx);

static void scout_scan_maps(scout_maps_line_fn fn, void *ctx) {
    int mfd = open("/proc/self/maps", O_RDONLY);
    if (mfd < 0) return;
    char buf[4096];
    size_t have = 0;
    int stop = 0;
    while (!stop) {
        ssize_t r = read(mfd, buf + have, sizeof(buf) - have);
        if (r <= 0) break;
        have += (size_t) r;
        size_t start = 0;
        for (size_t i = 0; i < have && !stop; i++) {
            if (buf[i] != '\n') continue;
            stop = fn(buf + start, i - start, ctx);
            start = i + 1;
        }
        // Keep the unfinished last line; a line longer than the buffer is dropped.
        if (start == 0 && have == sizeof(buf)) have = 0;
        else { memmove(buf, buf + start, have - start); have -= start; }
    }
    close(mfd);
}

// base: the start of the "[anon:abort message]" mapping, found by scout_write_maps.
static void scout_write_abort_message(int fd, uintptr_t base) {
    if (!base) return;
    const uint64_t *magic = (const uint64_t *) base;
    if (magic[0] != SCOUT_ABORT_MAGIC1 || magic[1] != SCOUT_ABORT_MAGIC2) return;
    // struct abort_msg_t { size_t size; char msg[0]; }; size counts the struct itself.
    size_t total = *(const size_t *) (base + 2 * sizeof(uint64_t));
    const char *msg = (const char *) (base + 2 * sizeof(uint64_t) + sizeof(size_t));
    if (total <= sizeof(size_t)) return;
    size_t len = total - sizeof(size_t);
    if (len > SCOUT_ABORT_MAX) len = SCOUT_ABORT_MAX;
    char out[SCOUT_ABORT_MAX * 2 + 32];
    size_t j = 0;
    memcpy(out, "abort_message ", 14);
    j = 14;
    for (size_t i = 0; i < len && msg[i]; i++) {
        char c = msg[i];
        if (c == '\\') { out[j++] = '\\'; out[j++] = '\\'; }
        else if (c == '\n') { out[j++] = '\\'; out[j++] = 'n'; }
        else if (c == '\r') continue;
        else out[j++] = c;
    }
    out[j++] = '\n';
    ssize_t w = write(fd, out, j); (void) w;
}

// ---- the mappings holding pc and lr, so the lr check doesn't depend on the capped maps copy ----
static void scout_context_pc_lr(void *uc_void, uintptr_t *pc, uintptr_t *lr) {
    *pc = 0;
    *lr = 0;
    if (!uc_void) return;
    ucontext_t *uc = (ucontext_t *) uc_void;
#if defined(__aarch64__)
    *pc = (uintptr_t) uc->uc_mcontext.pc;
    *lr = (uintptr_t) uc->uc_mcontext.regs[30];
#elif defined(__arm__)
    *pc = (uintptr_t) uc->uc_mcontext.arm_pc;
    *lr = (uintptr_t) uc->uc_mcontext.arm_lr;
#elif defined(__x86_64__)
    *pc = (uintptr_t) uc->uc_mcontext.gregs[REG_RIP]; // x86 has no link register
#elif defined(__i386__)
    *pc = (uintptr_t) uc->uc_mcontext.gregs[REG_EIP];
#endif
}

// ---- /proc/self/maps, read once: a delimited copy (capped), then the lines of the mappings
// holding pc and lr (so the lr check doesn't depend on the capped copy), and where the abort
// message lives. ----
#define SCOUT_MAPS_CAP 131072
#define SCOUT_MAP_LINE_MAX 1024

struct scout_maps_pass {
    int fd;
    long copied;
    int copy_full;
    uintptr_t addrs[2]; // pc, lr
    int found[2];
    char lines[2][SCOUT_MAP_LINE_MAX];
    size_t lens[2];
    int want_abort;
    uintptr_t abort_base;
};

// Static: the handler runs once (g_handling), and its stack may be a small alternate one.
static struct scout_maps_pass g_maps_pass;

static int scout_maps_pass_cb(const char *line, size_t len, void *ctx) {
    struct scout_maps_pass *m = (struct scout_maps_pass *) ctx;
    if (!m->copy_full) {
        if (m->copied + (long) len + 1 > SCOUT_MAPS_CAP) {
            m->copy_full = 1;
        } else {
            ssize_t w = write(m->fd, line, len); (void) w;
            w = write(m->fd, "\n", 1); (void) w;
            m->copied += (long) len + 1;
        }
    }
    const char *dash = memchr(line, '-', len);
    const char *sp = dash ? memchr(dash, ' ', len - (size_t) (dash - line)) : NULL;
    if (sp) {
        uintptr_t lo = scout_parse_hex(line, dash);
        uintptr_t hi = scout_parse_hex(dash + 1, sp);
        for (int k = 0; k < 2; k++) {
            if (m->found[k] || m->addrs[k] < lo || m->addrs[k] >= hi) continue;
            m->found[k] = 1;
            size_t n = len < SCOUT_MAP_LINE_MAX ? len : SCOUT_MAP_LINE_MAX;
            memcpy(m->lines[k], line, n);
            m->lens[k] = n;
        }
    }
    static const char tag[] = "[anon:abort message]";
    if (m->want_abort && !m->abort_base && len >= sizeof(tag) - 1 && memcmp(line + len - (sizeof(tag) - 1), tag, sizeof(tag) - 1) == 0) {
        m->abort_base = scout_parse_hex(line, line + len);
    }
    // Done when the copy is full and every mapping looked for is found.
    return m->copy_full && m->found[0] && m->found[1] && (!m->want_abort || m->abort_base);
}

// Returns the abort message mapping's start (looked for only with want_abort), or 0.
static uintptr_t scout_write_maps(int fd, void *uc, int want_abort) {
    struct scout_maps_pass *m = &g_maps_pass;
    memset(m, 0, sizeof(*m));
    m->fd = fd;
    m->want_abort = want_abort;
    uintptr_t pc, lr;
    scout_context_pc_lr(uc, &pc, &lr);
    // Untag the pointer-authentication bits of lr: xpaclri (a hint, a no-op without PAC) strips
    // them from x30, the mask is the fallback (user addresses are below 2^48). A Thumb return
    // address has bit 0 set.
#if defined(__aarch64__)
    register uintptr_t x30 __asm__("x30") = lr;
    __asm__ volatile("hint #7" : "+r"(x30));
    lr = x30 & 0x0000ffffffffffffULL;
#elif defined(__arm__)
    lr &= ~(uintptr_t) 1;
#endif
    m->addrs[0] = pc;
    m->addrs[1] = lr;
    m->found[0] = pc == 0;
    m->found[1] = lr == 0;

    ssize_t w = write(fd, "maps_begin\n", 11); (void) w;
    scout_scan_maps(scout_maps_pass_cb, m);
    w = write(fd, "maps_end\n", 9); (void) w;

    // The stripped lr, for the parser: the mask alone leaves PAC bits 39-47 on a 39-bit-VA kernel.
    if (lr != 0) {
        char line[48];
        int n = snprintf(line, sizeof(line), "lr_stripped 0x%lx\n", (unsigned long) lr);
        if (n > 0) { w = write(fd, line, (size_t) n); (void) w; }
    }
    const char *tags[2] = {"map_pc ", "map_lr "};
    for (int k = 0; k < 2; k++) {
        if (m->addrs[k] == 0 || m->lens[k] == 0) continue;
        w = write(fd, tags[k], 7); (void) w;
        w = write(fd, m->lines[k], m->lens[k]); (void) w;
        w = write(fd, "\n", 1); (void) w;
    }
    return m->abort_base;
}

// ---- binary images (captured at install, and again after a crash report is written) ----
static void scout_hex(const unsigned char *bytes, size_t len, char *out, size_t out_sz) {
    static const char *hx = "0123456789abcdef";
    size_t j = 0;
    for (size_t i = 0; i < len && j + 2 < out_sz; i++) {
        out[j++] = hx[(bytes[i] >> 4) & 0xF];
        out[j++] = hx[bytes[i] & 0xF];
    }
    out[j] = '\0';
}

// Extract the NT_GNU_BUILD_ID (as hex) from one loaded image's PT_NOTE segments.
static void scout_build_id_of(struct dl_phdr_info *info, char *build_id, size_t build_id_sz) {
    build_id[0] = '\0';
    for (int i = 0; i < info->dlpi_phnum; i++) {
        const ElfW(Phdr) *ph = &info->dlpi_phdr[i];
        if (ph->p_type != PT_NOTE) continue;
        const char *p = (const char *) (info->dlpi_addr + ph->p_vaddr);
        const char *end = p + ph->p_memsz;
        while (p + sizeof(ElfW(Nhdr)) <= end) {
            const ElfW(Nhdr) *nh = (const ElfW(Nhdr) *) p;
            const char *name = p + sizeof(ElfW(Nhdr));
            const unsigned char *desc = (const unsigned char *) (name + ((nh->n_namesz + 3) & ~3));
            if (nh->n_type == NT_GNU_BUILD_ID && nh->n_namesz == 4 && memcmp(name, "GNU", 3) == 0) {
                scout_hex(desc, nh->n_descsz, build_id, build_id_sz);
                return;
            }
            p = (const char *) desc + ((nh->n_descsz + 3) & ~3);
        }
    }
}

static int scout_image_cb(struct dl_phdr_info *info, size_t size, void *data) {
    (void) size;
    int fd = *(int *) data;
    char build_id[64];
    scout_build_id_of(info, build_id, sizeof(build_id));
    const char *name = (info->dlpi_name && info->dlpi_name[0]) ? info->dlpi_name : "app_process";
    // The end of its highest PT_LOAD segment, from the load bias (dlpi_addr, the load_address
    // written): load_address + image_size bounds every address in the image.
    uintptr_t lo = UINTPTR_MAX, hi = 0;
    for (int i = 0; i < info->dlpi_phnum; i++) {
        const ElfW(Phdr) *ph = &info->dlpi_phdr[i];
        if (ph->p_type != PT_LOAD) continue;
        if (ph->p_vaddr < lo) lo = ph->p_vaddr;
        if (ph->p_vaddr + ph->p_memsz > hi) hi = ph->p_vaddr + ph->p_memsz;
    }
    unsigned long extent = hi > lo ? (unsigned long) hi : 0;
    char line[1100];
    // "<name> <load address> <build id or -> <size>"; "-" keeps the fields apart without one.
    int n = snprintf(line, sizeof(line), "%s 0x%lx %s 0x%lx\n", name,
                     (unsigned long) info->dlpi_addr, build_id[0] ? build_id : "-", extent);
    if (n > 0) { ssize_t w = write(fd, line, (size_t) n); (void) w; }
    return 0;
}

static void scout_capture_images(void) {
    int fd = open(g_images_tmp_path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd < 0) return;
    dl_iterate_phdr(scout_image_cb, &fd);
    close(fd);
    rename(g_images_tmp_path, g_images_path);
}

// ---- signal handler ----
// A capture stuck on the loader lock must not turn the crash into a hang: hand the crash to the
// chained handlers (debuggerd, other SDKs) as if this handler had finished.
static void scout_capture_timeout(int unused) {
    (void) unused;
    sigaction(SIGALRM, &g_old_alarm, NULL);
    for (int i = 0; i < SCOUT_NUM_SIGNALS; i++) sigaction(g_signals[i], &g_old[i], NULL);
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, g_crash_sig);
    sigprocmask(SIG_UNBLOCK, &set, NULL);
    raise(g_crash_sig);
    _exit(128 + g_crash_sig);
}

// Arms a one-shot SIGALRM aimed at the calling (crashing) thread, so the timeout re-raises the
// crash on the thread that crashed, where alarm() would let the kernel pick any thread. It can't
// be created at install time: a SIGEV_THREAD_ID timer is bound to its thread when created. Raw
// syscalls, so no libc lock is taken (Bionic's timer_create is this one syscall for
// SIGEV_THREAD_ID anyway); each is async-signal-safe.
static int scout_arm_timeout(int *timer_id, int seconds) {
    // The crashing thread may block SIGALRM (many apps' threads do); the timeout must reach it.
    sigset_t alarm_set;
    sigemptyset(&alarm_set);
    sigaddset(&alarm_set, SIGALRM);
    sigprocmask(SIG_UNBLOCK, &alarm_set, NULL);
    struct sigevent sev;
    memset(&sev, 0, sizeof(sev));
    sev.sigev_notify = SIGEV_THREAD_ID;
    sev.sigev_signo = SIGALRM;
    sev.sigev_notify_thread_id = (pid_t) syscall(SYS_gettid);
    if (syscall(SYS_timer_create, CLOCK_MONOTONIC, &sev, timer_id) != 0) return 0;
    struct itimerspec its;
    memset(&its, 0, sizeof(its));
    its.it_value.tv_sec = seconds;
    if (syscall(SYS_timer_settime, *timer_id, 0, &its, NULL) != 0) {
        syscall(SYS_timer_delete, *timer_id);
        return 0;
    }
    return 1;
}

static void scout_handler(int sig, siginfo_t *info, void *uc) {
    long now = scout_monotonic_seconds(); // clock_gettime is async-signal-safe
    // A fault inside the handler: give up. An earlier crash whose chained handler recovered (the
    // process lived on) long ago: this is a fresh crash, handled as one.
    if (g_handling && now - g_handling_since < SCOUT_HANDLING_MAX_SECONDS) _exit(1);
    g_handling_since = now;
    g_handling = 1;

    int fd = open(g_crash_path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd >= 0) {
        char header[256];
        int n = snprintf(header, sizeof(header), "signal %d %s code %d fault_addr 0x%lx\n",
                         sig, scout_signal_name(sig), info ? info->si_code : 0,
                         (unsigned long) (info ? (uintptr_t) info->si_addr : 0));
        if (n > 0) { ssize_t w = write(fd, header, (size_t) n); (void) w; }
        char tc[48];
        int tn = snprintf(tc, sizeof(tc), "thread_count %d\n", scout_thread_count());
        if (tn > 0) { ssize_t w = write(fd, tc, (size_t) tn); (void) w; }
        // The registers and the stack first: the extras after them read more memory and files.
        scout_write_registers(fd, uc);
        struct scout_bt_state st = {fd, 0};
        _Unwind_Backtrace(scout_unwind_cb, &st);
        scout_write_thread(fd);
        uintptr_t abort_base = scout_write_maps(fd, uc, sig == SIGABRT);
        if (sig == SIGABRT) scout_write_abort_message(fd, abort_base);
        close(fd);
        // Libraries loaded after install (an app's own .so usually is) are missing from the
        // install-time list, so their frames can't be symbolicated. Not async-signal-safe: it
        // takes the loader lock, as the unwind above already does on arm64. The list is renamed
        // into place, so a failure here keeps the install-time list; a fault here would skip the
        // chained handlers, as a fault in the unwind would; a lock held elsewhere is cut short
        // by the timer (alarm() only if the timer can't be made).
        g_crash_sig = sig;
        struct sigaction on_alarm;
        memset(&on_alarm, 0, sizeof(on_alarm));
        on_alarm.sa_handler = scout_capture_timeout;
        sigemptyset(&on_alarm.sa_mask);
        sigaction(SIGALRM, &on_alarm, &g_old_alarm);
        int timer_id = 0;
        int armed = scout_arm_timeout(&timer_id, 2);
        if (!armed) alarm(2);
        scout_capture_images();
        if (armed) syscall(SYS_timer_delete, timer_id); else alarm(0);
        sigaction(SIGALRM, &g_old_alarm, NULL);
    }

    for (int i = 0; i < SCOUT_NUM_SIGNALS; i++) sigaction(g_signals[i], &g_old[i], NULL);
    raise(sig);
}

JNIEXPORT void JNICALL
Java_io_base14_scout_android_instrumentation_NativeCrashHandler_nativeInstall(JNIEnv *env, jobject thiz,
                                                                              jstring crashPath,
                                                                              jstring imagesPath) {
    (void) thiz;
    const char *cp = (*env)->GetStringUTFChars(env, crashPath, NULL);
    if (cp) { strncpy(g_crash_path, cp, sizeof(g_crash_path) - 1); (*env)->ReleaseStringUTFChars(env, crashPath, cp); }
    const char *ip = (*env)->GetStringUTFChars(env, imagesPath, NULL);
    if (ip) { strncpy(g_images_path, ip, sizeof(g_images_path) - 1); (*env)->ReleaseStringUTFChars(env, imagesPath, ip); }
    snprintf(g_images_tmp_path, sizeof(g_images_tmp_path), "%s.tmp", g_images_path);

    scout_capture_images();

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = scout_handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);
    for (int i = 0; i < SCOUT_NUM_SIGNALS; i++) sigaction(g_signals[i], &sa, &g_old[i]);
}

// Read by the ANR watchdog: while the handler runs, a stopped main thread is a crash, not a hang.
JNIEXPORT jboolean JNICALL
Java_io_base14_scout_android_instrumentation_NativeCrashHandler_nativeIsHandling(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    if (!g_handling) return JNI_FALSE;
    return scout_monotonic_seconds() - g_handling_since < SCOUT_HANDLING_MAX_SECONDS ? JNI_TRUE : JNI_FALSE;
}

// ---- ndk.build_id: build-id of the SDK's own native library ----
typedef struct {
    const char *needle;
    char *out;
    size_t out_sz;
    int found;
} scout_bid_ctx;

static int scout_bid_cb(struct dl_phdr_info *info, size_t size, void *data) {
    (void) size;
    scout_bid_ctx *ctx = (scout_bid_ctx *) data;
    const char *name = info->dlpi_name ? info->dlpi_name : "";
    if (strstr(name, ctx->needle) == NULL) return 0;
    scout_build_id_of(info, ctx->out, ctx->out_sz);
    ctx->found = 1;
    return 1; // stop iteration once found
}

JNIEXPORT jstring JNICALL
Java_io_base14_scout_android_instrumentation_NativeLibInfo_nativeBuildId(JNIEnv *env, jobject thiz) {
    (void) thiz;
    char build_id[64] = "";
    scout_bid_ctx ctx = {"libscout_crash.so", build_id, sizeof(build_id), 0};
    dl_iterate_phdr(scout_bid_cb, &ctx);
    if (!ctx.found || build_id[0] == '\0') return NULL;
    return (*env)->NewStringUTF(env, build_id);
}
