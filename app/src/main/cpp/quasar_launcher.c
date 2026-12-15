/* init executes this ELF directly. No shell, am, pm, su or run-as bootstrap. */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define APP_DIR "/data/user/0/ru.geministation"
#define KEY_PATH APP_DIR "/files/adb-helper.key"
#define LOCK_PATH "/data/local/tmp/openio-gemini-boot.lock"
#define HELPER_PACKAGE "ru.geministation.buttonhelper"

static volatile sig_atomic_t stopping;
static volatile sig_atomic_t helper_pid;

static void stop(int signal_number) {
    (void)signal_number;
    stopping = 1;
    if (helper_pid > 0) kill((pid_t)helper_pid, SIGTERM);
}

static long long seconds_now(void) {
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now)) return -1;
    return (long long)now.tv_sec;
}

static void clear_key(unsigned char *key, size_t size) {
    volatile unsigned char *p = key;
    while (size--) *p++ = 0;
}

static int shell_identity(void) {
    /* Match the ordinary ADB shell; the helper also verifies UID 2000 itself. */
    const gid_t groups[] = {2000, 1004, 1007, 1011, 1015, 1028,
                           3001, 3002, 3003, 3006, 3009, 3011};
    if (setgroups(sizeof(groups) / sizeof(groups[0]), groups) ||
        setgid(2000) || setuid(2000)) return -1;
    return getuid() == 2000 && geteuid() == 2000 ? 0 : -1;
}

/* Bounded command output. All commands are fixed argv passed directly to ELF. */
static int command(char *const argv[], char *output, size_t capacity) {
    int fds[2];
    if (pipe2(fds, O_CLOEXEC)) return -1;
    pid_t child = fork();
    if (child == 0) {
        close(fds[0]);
        if (dup2(fds[1], STDOUT_FILENO) < 0) _exit(126);
        close(fds[1]);
        if (shell_identity()) _exit(126);
        execv(argv[0], argv);
        _exit(127);
    }
    close(fds[1]);
    if (child < 0) { close(fds[0]); return -1; }
    if (fcntl(fds[0], F_SETFL, O_NONBLOCK) < 0) {
        kill(child, SIGKILL);
        while (waitpid(child, NULL, 0) < 0 && errno == EINTR) {}
        close(fds[0]);
        return -1;
    }
    size_t used = 0;
    int status = 0, finished = 0, failed = 0;
    long long deadline = seconds_now() + 12;
    while (!finished && !stopping && seconds_now() < deadline) {
        struct pollfd ready = {.fd = fds[0], .events = POLLIN};
        if (poll(&ready, 1, 100) > 0 && (ready.revents & POLLIN)) {
            char block[512];
            ssize_t count = read(fds[0], block, sizeof(block));
            if (count > 0) {
                if ((size_t)count >= capacity - used) { failed = 1; break; }
                memcpy(output + used, block, (size_t)count);
                used += (size_t)count;
            }
        }
        pid_t result = waitpid(child, &status, WNOHANG);
        if (result == child) finished = 1;
        else if (result < 0 && errno != EINTR) { failed = 1; break; }
    }
    if (!finished) {
        kill(child, SIGKILL);
        while (waitpid(child, &status, 0) < 0 && errno == EINTR) {}
        failed = 1;
    } else {
        /* Drain bytes written immediately before exit; the pipe is now finite. */
        char block[512];
        ssize_t count;
        while ((count = read(fds[0], block, sizeof(block))) > 0) {
            if ((size_t)count >= capacity - used) { failed = 1; break; }
            memcpy(output + used, block, (size_t)count);
            used += (size_t)count;
        }
    }
    close(fds[0]);
    output[used] = '\0';
    return !failed && WIFEXITED(status) && WEXITSTATUS(status) == 0 ? 0 : -1;
}

static int helper_apk(char *path, size_t capacity) {
    char output[PATH_MAX + 64];
    char *const argv[] = {"/system/bin/cmd", "package", "path", "--user", "0",
                          HELPER_PACKAGE, NULL};
    if (command(argv, output, sizeof(output))) return -1;
    size_t length = strlen(output);
    if (length && output[length - 1] == '\n') output[--length] = '\0';
    if (strncmp(output, "package:/data/app/", 18) || strchr(output, '\n') ||
        strchr(output, '\r')) return -1;
    char canonical[PATH_MAX];
    if (!realpath(output + 8, canonical)) return -1;
    length = strlen(canonical);
    struct stat info;
    if (strncmp(canonical, "/data/app/", 10) || length < 9 ||
        strcmp(canonical + length - 9, "/base.apk") || length >= capacity ||
        stat(canonical, &info) || !S_ISREG(info.st_mode) ||
        info.st_size <= 0 || info.st_size > 50 * 1024 * 1024) return -1;
    memcpy(path, canonical, length + 1);
    return 0;
}

static int read_key(unsigned char key[32]) {
    struct stat app, info;
    if (stat(APP_DIR, &app) || !S_ISDIR(app.st_mode) || app.st_uid < 10000) return -1;
    int fd = open(KEY_PATH, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return -1;
    int ok = !fstat(fd, &info) && S_ISREG(info.st_mode) && info.st_size == 32 &&
             info.st_uid == app.st_uid && !(info.st_mode & 0007);
    size_t used = 0;
    while (ok && used < 32) {
        ssize_t count = read(fd, key + used, 32 - used);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) { ok = 0; break; }
        used += (size_t)count;
    }
    close(fd);
    if (!ok) clear_key(key, 32);
    return ok ? 0 : -1;
}

static int helper_running(void) {
    DIR *proc = opendir("/proc");
    if (!proc) return 0;
    struct dirent *entry;
    int found = 0;
    while ((entry = readdir(proc))) {
        char *end;
        long pid = strtol(entry->d_name, &end, 10);
        if (*end || pid <= 0) continue;
        char path[96], name[64] = {0};
        struct stat info;
        snprintf(path, sizeof(path), "/proc/%ld", pid);
        if (stat(path, &info) || info.st_uid != 2000) continue;
        snprintf(path, sizeof(path), "/proc/%ld/cmdline", pid);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        ssize_t count = read(fd, name, sizeof(name) - 1);
        close(fd);
        if (count > 0 && !strcmp(name, "gemini_button")) { found = 1; break; }
    }
    closedir(proc);
    return found;
}

static pid_t start_helper(const char *apk, unsigned char key[32]) {
    int fds[2];
    if (pipe2(fds, O_CLOEXEC)) { clear_key(key, 32); return -1; }
    pid_t child = fork();
    if (child == 0) {
        close(fds[1]);
        clear_key(key, 32);
        if (dup2(fds[0], STDIN_FILENO) < 0) _exit(126);
        close(fds[0]);
        if (shell_identity() || setenv("CLASSPATH", apk, 1)) _exit(126);
        execl("/system/bin/app_process", "app_process", "/system/bin",
              "--nice-name=gemini_button", "ru.geministation.buttonhelper.ShellButtonMonitor",
              "--key-stdin", (char *)NULL);
        _exit(127);
    }
    close(fds[0]);
    int ok = child > 0;
    size_t sent = 0;
    while (ok && sent < 32) {
        ssize_t count = write(fds[1], key + sent, 32 - sent);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) { ok = 0; break; }
        sent += (size_t)count;
    }
    clear_key(key, 32);
    close(fds[1]);
    if (!ok && child > 0) {
        kill(child, SIGKILL);
        while (waitpid(child, NULL, 0) < 0 && errno == EINTR) {}
    }
    return ok ? child : -1;
}

static int permissive(void) {
    char value = 0;
    int fd = open("/sys/fs/selinux/enforce", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    ssize_t count = read(fd, &value, 1);
    close(fd);
    return count == 1 && value == '0';
}

int main(int argc, char **argv) {
    if (argc > 2 || (argc == 2 && strcmp(argv[1], "--check"))) return 2;
    if (getuid() != 0) { fprintf(stderr, "openio-gemini: root bootstrap required\n"); return 1; }
    umask(0077);
    setenv("PATH", "/system/bin:/system/xbin:/sbin", 1);
    setenv("ANDROID_ROOT", "/system", 1);
    setenv("ANDROID_DATA", "/data", 1);
    setenv("ANDROID_RUNTIME_ROOT", "/system", 1);
    unsetenv("CLASSPATH");
    signal(SIGTERM, stop);
    signal(SIGINT, stop);
    signal(SIGPIPE, SIG_IGN);
    if (argc == 2) {
        unsigned char key[32] = {0};
        char apk[PATH_MAX];
        int ok = permissive() && !helper_apk(apk, sizeof(apk)) && !read_key(key);
        clear_key(key, sizeof(key));
        printf("openio-gemini: prerequisites %s; helper UID=2000; key not logged\n", ok ? "OK" : "unavailable");
        return ok ? 0 : 1;
    }
    int lock = open(LOCK_PATH, O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
    struct stat info;
    if (lock < 0 || fstat(lock, &info) || !S_ISREG(info.st_mode) || info.st_uid != 0) return 1;
    if (flock(lock, LOCK_EX | LOCK_NB)) {
        int already_running = errno == EWOULDBLOCK;
        close(lock);
        return already_running ? 0 : 1;
    }
    int log = open("/data/local/tmp/openio-gemini-boot.log",
                   O_WRONLY | O_APPEND | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (log < 0 || fstat(log, &info) || !S_ISREG(info.st_mode) || info.st_uid != 0) {
        if (log >= 0) close(log);
        close(lock);
        return 1;
    }
    if ((info.st_size > 131072 && ftruncate(log, 0)) ||
        dup2(log, STDOUT_FILENO) < 0 || dup2(log, STDERR_FILENO) < 0) {
        close(log);
        close(lock);
        return 1;
    }
    close(log);
    int ready = 0;
    for (int attempt = 0; attempt < 120 && !stopping; ++attempt) {
        if (permissive()) { ready = 1; break; }
        sleep(1);
    }
    if (!ready || stopping) { fprintf(stderr, "openio-gemini: runtime not ready\n"); close(lock); return 1; }
    char output[4096];
    char *const start[] = {"/system/bin/cmd", "activity", "start-foreground-service",
                          "--user", "0", "-n", "quasar.rubcut.openio/.service.QuasarService", NULL};
    ready = 0;
    for (int attempt = 0; attempt < 12 && !stopping; ++attempt) {
        if (!command(start, output, sizeof(output)) && !strstr(output, "Error:")) { ready = 1; break; }
        sleep(5);
    }
    fprintf(stderr, "openio-gemini: OpenIO start %s\n", ready ? "OK" : "failed");
    /* Remain alive for init: exiting a oneshot service can kill its children. */
    while (!stopping) {
        if (helper_running()) { sleep(5); continue; }
        unsigned char key[32] = {0};
        char apk[PATH_MAX];
        if (helper_apk(apk, sizeof(apk)) || read_key(key)) {
            clear_key(key, sizeof(key));
            fprintf(stderr, "openio-gemini: waiting for helper APK/key\n");
            sleep(10);
            continue;
        }
        pid_t child = start_helper(apk, key);
        if (child > 0) {
            helper_pid = (sig_atomic_t)child;
            if (stopping) kill(child, SIGTERM);
            int status = 0;
            while (waitpid(child, &status, 0) < 0 && errno == EINTR) {}
            helper_pid = 0;
            fprintf(stderr, "openio-gemini: helper exited; restart pending\n");
        }
        if (!stopping) sleep(10);
    }
    close(lock);
    return ready ? 0 : 1;
}
