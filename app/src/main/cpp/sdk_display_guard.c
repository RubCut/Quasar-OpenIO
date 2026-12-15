/* Root-only, firmware-specific LED handoff. No stock file or executable code writes.
 * See docs/sdk-display-handoff.md for the service/build contract. */
#define _GNU_SOURCE
#include <dirent.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <limits.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

#define APK "/system/priv-app/ServicesIosdk/ServicesIosdk.apk"
#define APK_OFFSET UINT64_C(0x1488000)
#define MAGIC UINT64_C(0x4f494f4c45443031)
static const uint8_t build_id[20] = {
    0x7b,0xb6,0x01,0x5e,0xd1,0x06,0xc6,0xec,0xfa,0x5d,
    0xe3,0x6b,0x77,0xaa,0xb7,0x07,0x9f,0xa5,0x60,0x7f,
};
/* YandexStationFrontalController::draw and YandexStationHeadController::draw.
 * Both are void methods; the replacement is an existing, verified RET. */
static const uint64_t slots[2] = {0x489de90, 0x48a16f8};
static const uint64_t methods[2] = {0x455582c, 0x458f628};
static const uint8_t prologues[2][16] = {
    {0xfd,0x7b,0xbd,0xa9,0xf6,0x57,0x01,0xa9,0xf4,0x4f,0x02,0xa9,0xfd,0x03,0x00,0x91},
    {0x08,0x80,0x40,0x39,0x28,0x02,0x00,0x34,0xfd,0x7b,0xbe,0xa9,0xf4,0x4f,0x01,0xa9},
};
static const uint64_t noop = 0x455e300;
typedef struct {
    uint64_t magic, born, owner_born, guard_born, base, original[2];
    int32_t pid, owner, guard;
    uint32_t owner_uid;
} Backup;
static int fail(const char *s) { fprintf(stderr, "ERROR %s: %s\n", s, strerror(errno)); return 1; }
static bool read_at(int fd, void *p, size_t n, uint64_t off) {
    return pread(fd, p, n, (off_t)off) == (ssize_t)n;
}
static bool write_at(int fd, const void *p, size_t n, uint64_t off) {
    return pwrite(fd, p, n, (off_t)off) == (ssize_t)n;
}
static uint64_t starttime(int pid, char *state) {
    char path[64], buf[4096];
    snprintf(path, sizeof(path), "/proc/%d/stat", pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    ssize_t n = read(fd, buf, sizeof(buf)-1); close(fd);
    if (n <= 0) return 0;
    buf[n] = 0;
    char *p = strrchr(buf, ')');
    if (!p || p[1] != ' ') return 0;
    p += 2;
    if (state) *state = *p;
    for (int field = 3; field < 22; ++field) {
        p = strchr(p, ' '); if (!p) return 0; ++p;
    }
    return strtoull(p, NULL, 10);
}
static bool same(int pid, uint64_t born) {
    char state = 0;
    return born && starttime(pid, &state) == born && state != 'Z' && state != 'X';
}
static bool sdk_process(int pid) {
    char path[64], name[128] = {0};
    snprintf(path, sizeof(path), "/proc/%d/cmdline", pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t n = read(fd, name, sizeof(name)-1); close(fd);
    return n > 0 && !strcmp(name, "com.yandex.io.sdk");
}
static int sdk_pid(void) {
    DIR *d = opendir("/proc"); if (!d) return -1;
    int pid = 0; struct dirent *e;
    while ((e = readdir(d))) {
        char *end; long p = strtol(e->d_name, &end, 10);
        if (*end || p <= 0 || p > INT_MAX || !sdk_process((int)p)) continue;
        if (pid) { pid = -1; break; } /* Never guess between processes. */
        pid = (int)p;
    }
    closedir(d); return pid;
}
static bool resume_sdk(void) {
    int pid = sdk_pid();
    if (!pid) return true;
    if (pid < 0) return false;
    uint64_t born = starttime(pid, NULL);
    return same(pid, born) && sdk_process(pid) && !kill(pid, SIGCONT);
}
static uint64_t library_base(int pid) {
    char path[64], line[1024];
    snprintf(path, sizeof(path), "/proc/%d/maps", pid);
    FILE *f = fopen(path, "re"); if (!f) return 0;
    uint64_t result = 0;
    while (fgets(line, sizeof(line), f)) {
        uint64_t lo, hi, off; char perms[5], file[768] = {0};
        if (sscanf(line, "%" SCNx64 "-%" SCNx64 " %4s %" SCNx64 " %*s %*s %767s",
                   &lo, &hi, perms, &off, file) == 5 && off == APK_OFFSET &&
            !strcmp(file, APK) && !strcmp(perms, "r-xp") && hi-lo >= 0x45ec000) {
            if (result) { result = 0; break; }
            result = lo;
        }
    }
    fclose(f); return result;
}
static bool version_ok(int fd, uint64_t base) {
    Elf64_Ehdr eh;
    if (!read_at(fd, &eh, sizeof(eh), base) || memcmp(eh.e_ident, ELFMAG, SELFMAG) ||
        eh.e_ident[EI_CLASS] != ELFCLASS64 || eh.e_ident[EI_DATA] != ELFDATA2LSB ||
        eh.e_machine != EM_AARCH64 || eh.e_phnum != 9 || eh.e_phentsize != sizeof(Elf64_Phdr)) return false;
    bool note_ok = false;
    for (int i = 0; i < eh.e_phnum; ++i) {
        Elf64_Phdr ph;
        if (!read_at(fd, &ph, sizeof(ph), base + eh.e_phoff + i*sizeof(ph))) return false;
        if (ph.p_type != PT_NOTE || ph.p_memsz > 4096) continue;
        uint8_t notes[4096];
        if (!read_at(fd, notes, ph.p_memsz, base + ph.p_vaddr)) return false;
        for (size_t p = 0; p + sizeof(Elf64_Nhdr) <= ph.p_memsz;) {
            Elf64_Nhdr nh; memcpy(&nh, notes+p, sizeof(nh)); p += sizeof(nh);
            size_t ns = ((size_t)nh.n_namesz+3)&~(size_t)3;
            size_t ds = ((size_t)nh.n_descsz+3)&~(size_t)3;
            if (ns > ph.p_memsz-p || ds > ph.p_memsz-p-ns) return false;
            if (nh.n_type == NT_GNU_BUILD_ID && nh.n_namesz == 4 && nh.n_descsz == 20 &&
                !memcmp(notes+p, "GNU", 4) && !memcmp(notes+p+ns, build_id, 20)) note_ok = true;
            p += ns+ds;
        }
    }
    uint32_t ret;
    if (!note_ok || !read_at(fd, &ret, sizeof(ret), base+noop) || ret != 0xd65f03c0) return false;
    for (int i = 0; i < 2; ++i) {
        uint8_t bytes[16];
        if (!read_at(fd, bytes, sizeof(bytes), base+methods[i]) || memcmp(bytes, prologues[i], sizeof(bytes))) return false;
    }
    return true;
}
static int memory(const Backup *b, bool writable) {
    if (!same(b->pid, b->born) || !sdk_process(b->pid) || library_base(b->pid) != b->base) return -1;
    char path[64]; snprintf(path, sizeof(path), "/proc/%d/mem", b->pid);
    int fd = open(path, (writable ? O_RDWR : O_RDONLY) | O_CLOEXEC);
    if (fd >= 0 && !version_ok(fd, b->base)) { close(fd); fd = -1; }
    return fd;
}
static bool entries(int fd, const Backup *b, bool patched) {
    for (int i = 0; i < 2; ++i) {
        uint64_t v;
        if (!read_at(fd, &v, 8, b->base+slots[i]) || v != b->base+(patched ? noop : methods[i])) return false;
    }
    return true;
}
static bool valid_backup(const Backup *b) {
    return b->magic == MAGIC && b->pid > 1 && b->owner > 1 && b->guard > 1 &&
        b->born && b->owner_born && b->guard_born && b->base &&
        b->original[0] == b->base+methods[0] && b->original[1] == b->base+methods[1];
}
static bool load_backup(int dir, Backup *b) {
    int fd = openat(dir, "backup", O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return false;
    struct stat st;
    bool ok = !fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_uid == 0 && st.st_size == sizeof(*b) &&
        read_at(fd, b, sizeof(*b), 0) && valid_backup(b);
    close(fd); return ok;
}
static bool restore(Backup *b) {
    if (!same(b->pid, b->born)) return true; /* Never write to a reused PID. */
    int fd = memory(b, true); if (fd < 0) return false;
    bool ok = true;
    for (int i = 0; i < 2; ++i) {
        uint64_t v;
        if (!read_at(fd, &v, 8, b->base+slots[i])) { ok = false; continue; }
        if (v == b->original[i]) continue;
        if (v != b->base+noop || !write_at(fd, &b->original[i], 8, b->base+slots[i])) ok = false;
    }
    ok = ok && entries(fd, b, false); close(fd);
    return ok;
}
static bool owner_matches(const Backup *b) { return same(b->owner, b->owner_born); }
static bool loss_marker(int dir, const Backup *b, const char *reason) {
    int fd = openat(dir, "../sdk-display-lost", O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return false;
    bool ok = dprintf(fd, "%s\n", reason) > 0 && !fchown(fd, b->owner_uid, b->owner_uid) && !fsync(fd);
    close(fd); return ok;
}
static void guard_loop(int dir, int lock, Backup b, int reply) {
    /* Only explicit release or owner death may restore while io is alive. */
    signal(SIGTERM, SIG_IGN); signal(SIGINT, SIG_IGN); signal(SIGHUP, SIG_IGN);
    b.guard = getpid(); b.guard_born = starttime(b.guard, NULL);
    int fd = memory(&b, true);
    bool ok = fd >= 0 && owner_matches(&b) && entries(fd, &b, false);
    b.magic = MAGIC;
    for (int i = 0; i < 2; ++i) b.original[i] = b.base+methods[i];
    int backup = ok ? openat(dir, "backup", O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600) : -1;
    ok = ok && backup >= 0 && write_at(backup, &b, sizeof(b), 0) && !fsync(backup);
    if (backup >= 0) close(backup);
    /* The complete backup is durable before the first memory write. */
    for (int i = 0; ok && i < 2; ++i) {
        uint64_t replacement = b.base+noop;
        ok = write_at(fd, &replacement, 8, b.base+slots[i]);
    }
    ok = ok && entries(fd, &b, true);
    if (fd >= 0) close(fd);
    if (ok) ok = same(b.pid, b.born) && !kill(b.pid, SIGCONT);
    if (!ok) {
        if (backup >= 0 && restore(&b)) unlinkat(dir, "backup", 0);
        (void)write(reply, "0", 1); _exit(1);
    }
    flock(lock, LOCK_UN);
    /* Drain any draw already executing before its vtable entry changed. */
    usleep(100000);
    (void)write(reply, "1", 1); close(reply);
    for (;;) {
        usleep(50000);
        if (flock(lock, LOCK_EX)) _exit(2);
        Backup current;
        if (!load_backup(dir, &current) || current.guard != b.guard || current.guard_born != b.guard_born) _exit(0);
        bool owner_alive = owner_matches(&b);
        bool sdk_alive = same(b.pid, b.born);
        if (!owner_alive || !sdk_alive) {
            if (owner_alive && !sdk_alive) {
                /* Closing the owner's FDs bounds writer competition to this 50ms probe.
                 * Persist the marker before killing; service must boot into stock. */
                if (!loss_marker(dir, &b, "io.sdk process exited or was replaced")) { flock(lock, LOCK_UN); continue; }
                if (owner_matches(&b)) kill(b.owner, SIGKILL);
            }
            if (restore(&b)) unlinkat(dir, "backup", 0);
            _exit(0);
        }
        flock(lock, LOCK_UN);
    }
}
int main(int argc, char **argv) {
    if (geteuid() != 0) { errno = EPERM; return fail("root required"); }
    if (argc < 3 || (strcmp(argv[1], "acquire") && strcmp(argv[1], "release") &&
                     strcmp(argv[1], "status") && strcmp(argv[1], "inspect"))) return fail("usage: acquire DIR OWNER | release/status DIR | inspect PID");
    if (!strcmp(argv[1], "inspect")) {
        Backup b = {.pid = atoi(argv[2])}; b.born = starttime(b.pid, NULL); b.base = library_base(b.pid);
        int fd = memory(&b, false);
        if (fd < 0) return fail("unsupported process/build-id/prologue");
        bool stock = entries(fd, &b, false), patched = entries(fd, &b, true); close(fd);
        printf("VERIFIED pid=%d base=%" PRIx64 " screen_ring=%s\n", b.pid, b.base, stock ? "stock" : patched ? "suppressed" : "unexpected");
        return stock || patched ? 0 : 1;
    }
    if (argc != (!strcmp(argv[1], "acquire") ? 4 : 3)) return fail("argument count");
    if (mkdir(argv[2], 0700) && errno != EEXIST) return fail("state directory");
    int dir = open(argv[2], O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    struct stat st;
    if (dir < 0 || fstat(dir, &st) || st.st_uid != 0 || (st.st_mode & 077)) return fail("state directory must be root-owned 0700");
    int lock = openat(dir, "lock", O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (lock < 0 || flock(lock, LOCK_EX)) return fail("lock");
    Backup b; bool exists = load_backup(dir, &b);
    if (!exists && fstatat(dir, "backup", &st, AT_SYMLINK_NOFOLLOW) == 0)
        return fail("invalid backup retained; manual recovery required");
    if (!strcmp(argv[1], "release")) {
        if (exists && !restore(&b)) return fail("restore verification failed; backup retained");
        if (exists) unlinkat(dir, "backup", 0);
        if (!resume_sdk()) return fail("stock pointers restored but SDK resume failed");
        puts("RELEASED"); return 0;
    }
    if (!strcmp(argv[1], "status")) {
        int fd = exists ? memory(&b, false) : -1;
        bool guard = exists && same(b.guard, b.guard_born);
        bool ready = fd >= 0 && entries(fd, &b, true) && guard && owner_matches(&b);
        if (fd >= 0) close(fd);
        printf("%s guard=%d pid=%d owner=%d watch=%d:%" PRIu64 "\n", ready ? "SUPPRESSED" : "RELEASED",
               guard, exists ? b.pid : 0, exists ? b.owner : 0, exists ? b.guard : 0, exists ? b.guard_born : UINT64_C(0));
        return 0;
    }
    int owner = atoi(argv[3]);
    if (exists) {
        int fd = memory(&b, false);
        bool ready = fd >= 0 && entries(fd, &b, true) && same(b.guard, b.guard_born) && owner_matches(&b) && b.owner == owner;
        if (fd >= 0) close(fd);
        if (ready) { printf("SUPPRESSED guard=1 pid=%d owner=%d\n", b.pid, owner); return 0; }
        return fail("existing lease needs explicit release");
    }
    memset(&b, 0, sizeof(b)); b.pid = sdk_pid(); b.owner = owner;
    b.born = starttime(b.pid, NULL); b.owner_born = starttime(owner, NULL); b.base = library_base(b.pid);
    char owner_path[64]; snprintf(owner_path, sizeof(owner_path), "/proc/%d", owner);
    if (owner <= 1 || owner == b.pid || !b.owner_born || stat(owner_path, &st)) return fail("invalid owner");
    b.owner_uid = st.st_uid;
    int fd = memory(&b, false);
    bool verified = fd >= 0 && entries(fd, &b, false);
    if (fd >= 0) close(fd);
    if (!verified) return fail("unsupported firmware/build-id/original pointers");
    int replies[2]; if (pipe(replies)) return fail("pipe");
    pid_t child = fork(); if (child < 0) return fail("fork");
    if (!child) {
        close(replies[0]); setsid();
        int null = open("/dev/null", O_RDWR);
        if (null >= 0) { dup2(null, 0); dup2(null, 1); dup2(null, 2); if (null > 2) close(null); }
        guard_loop(dir, lock, b, replies[1]); _exit(2);
    }
    close(replies[1]); close(lock); close(dir);
    char result = 0; ssize_t n = read(replies[0], &result, 1); close(replies[0]);
    if (n != 1 || result != '1') { waitpid(child, NULL, 0); return fail("acquire rolled back"); }
    printf("SUPPRESSED guard=1 pid=%d owner=%d\n", b.pid, owner); return 0;
}
