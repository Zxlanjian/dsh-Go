/*
 * dshchroot — minimal, single-use real chroot(2) launcher for the DSH Go local engine.
 *
 * ABI (fixed; do not extend without updating the caller in runtime/chroot):
 *   argv = [ libdshchroot.so, appDataDir, appUidDecimal, appSELinuxContext,
 *            "/usr/bin/env", "-i", ...guest argv... ]
 *   rootfs = appDataDir + "/files/runtime/rootfs"
 *
 * Started once, as root, by the dedicated, already-authorized Shizuku root UserService
 * for this package. It never escalates privileges, never sets setuid bits/capabilities, never uses
 * su/rootd, installs no daemon, and never touches phone control. appDataDir/uid/SELinux
 * context come from the trusted service (own package + Binder caller's /proc label); this
 * program re-validates them and refuses anything that does not match.
 *
 * Process topology (three roles). No PID namespace is used: many Android kernels disable
 * CLONE_NEWPID (unshare returns EINVAL), so isolation is a private mount namespace plus a
 * dedicated process group with a child subreaper, torn down with killpg(-pgid).
 *
 *   outer (host PID ns, root, this program)
 *     - validates argv/paths, opens+owner-checks appDataDir/{files,runtime,rootfs}, pins the
 *       rootfs by fd;
 *     - unshare(CLONE_NEWNS)+MS_REC|MS_PRIVATE (mount namespace only);
 *     - creates a lifetime pipe; it alone keeps the CLOEXEC write end; forks the reaper and
 *       puts it in its own process group (setpgid); keeps the write end open while stdin (from
 *       the supervisor) is open, discarding its bytes. Closing stdin, a signal, or the outer
 *       dying (kernel closes its fds) closes the write end (the single teardown signal). On
 *       teardown it killpg(-pgid)s the whole group and reaps the reaper.
 *
 *   reaper (leader of the guest process group)
 *     - closes the write end (so the guest never inherits it), keeps the read end; sets
 *       PR_SET_CHILD_SUBREAPER so orphaned grandchildren reparent to it;
 *     - forks the guest main process, then loops: poll(read) for EOF, waitpid(-1) to reap;
 *       when the guest main exits it records the exit code and _exit()s with it; on lifetime
 *       EOF it killpg(-getpgrp(), SIGKILL)s the group (guest + descendants + itself).
 *
 *   guest (child of the reaper, same process group)
 *     - closes the read end; writes the app SELinux exec context via the *host* procfs
 *       (/proc/self/attr/exec) BEFORE chroot — no libselinux, no guest /sys, no guest lib;
 *     - opens the trusted host /dev/null for the guest's stdin;
 *     - stages a minimal /dev in a tmpfs inside this private namespace (masking /mnt) by
 *       freshly creating empty files and MS_BIND-ing the host /dev/{null,zero,full,random,
 *       urandom} onto them (no mknod -> valid labels, real devices), plus fd/std symlinks,
 *       shm and an optional fresh devpts; then MS_BIND|MS_REC onto the fd-pinned guest /dev;
 *     - mounts a private, read-only /proc on the fd-pinned guest /proc;
 *     - fchdir+chroot(".") from the pinned fd, chdir("/"), points stdin at /dev/null, closes
 *       host fds, drops to appUid/appGid (gid == appUid) with only INTERNET(3003) added,
 *       no_new_privs, verifies capabilities are zero, chdir("/root") as the unprivileged uid,
 *       then execve("/usr/bin/env", guest_argv, {}). Host root never runs a guest program.
 *
 * Failure output is a fixed, concise stderr line with no guest environment or secrets.
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

#ifndef MS_NODEV
#define MS_NODEV (1 << 2)
#endif
#ifndef MS_NOEXEC
#define MS_NOEXEC (1 << 3)
#endif
#ifndef MS_NOSUID
#define MS_NOSUID (1 << 1)
#endif
#ifndef MS_RDONLY
#define MS_RDONLY 1
#endif
#ifndef MS_BIND
#define MS_BIND (1 << 12)
#endif
#ifndef MS_REC
#define MS_REC (1 << 14)
#endif
#ifndef MS_PRIVATE
#define MS_PRIVATE (1 << 18)
#endif
#ifndef PR_SET_NO_NEW_PRIVS
#define PR_SET_NO_NEW_PRIVS 38
#endif
#ifndef PR_GET_NO_NEW_PRIVS
#define PR_GET_NO_NEW_PRIVS 39
#endif
#ifndef PR_CAP_AMBIENT
#define PR_CAP_AMBIENT 47
#endif
#ifndef PR_CAP_AMBIENT_CLEAR_ALL
#define PR_CAP_AMBIENT_CLEAR_ALL 4
#endif
#ifndef PR_SET_CHILD_SUBREAPER
#define PR_SET_CHILD_SUBREAPER 36
#endif
#ifndef O_PATH
#define O_PATH 010000000
#endif

/* Android AID_INET: the only supplementary group the guest needs. */
#define AID_INET 3003

/* Linux capability ABI (avoids depending on <linux/capability.h>). */
struct ch_cap_header { uint32_t version; int pid; };
struct ch_cap_data { uint32_t effective; uint32_t permitted; uint32_t inheritable; };
#define CH_CAP_VERSION_3 0x20080522u

static const char *const PROG = "dshchroot";

extern char **environ;

static volatile sig_atomic_t g_stop = 0;
static sigset_t original_mask;
static sigset_t wait_mask;
static void child_changed(int sig) { (void)sig; }


static _Noreturn void die(const char *stage, int err) {
    char buf[192];
    int n = snprintf(buf, sizeof buf, "%s: %s: %s\n", PROG, stage,
                     err ? strerror(err) : "failed");
    if (n > 0) {
        ssize_t r = write(2, buf, (size_t)n);
        (void)r;
    }
    _exit(70);
}

static void warn_stage(const char *stage, int err) {
    char buf[192];
    int n = snprintf(buf, sizeof buf, "%s: warn: %s: %s\n", PROG, stage,
                     err ? strerror(err) : "unavailable");
    if (n > 0) {
        ssize_t r = write(2, buf, (size_t)n);
        (void)r;
    }
}

static void fd_path(char *out, size_t n, int fd) {
    snprintf(out, n, "/proc/self/fd/%d", fd);
}

static int open_dir_at(int base, const char *name) {
    return openat(base, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
}

/* Open an absolute directory path one component at a time, each with O_NOFOLLOW, so no
 * symlink and no ".." can redirect us. Returns a pinned fd to the final directory. */
static int open_abs_dir_nofollow(const char *path) {
    if (!path || path[0] != '/') {
        errno = EINVAL;
        return -1;
    }
    int fd = open("/", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) return -1;
    char *dup = strdup(path);
    if (!dup) {
        close(fd);
        errno = ENOMEM;
        return -1;
    }
    char *save = NULL;
    for (char *tok = strtok_r(dup, "/", &save); tok; tok = strtok_r(NULL, "/", &save)) {
        if (tok[0] == '\0' || (tok[0] == '.' && tok[1] == '\0')) continue;
        if (tok[0] == '.' && tok[1] == '.' && tok[2] == '\0') {
            free(dup);
            close(fd);
            errno = EINVAL;
            return -1;
        }
        int nfd = open_dir_at(fd, tok);
        int e = errno;
        close(fd);
        if (nfd < 0) {
            free(dup);
            errno = e;
            return -1;
        }
        fd = nfd;
    }
    free(dup);
    return fd;
}

static void require_dir_owned_by(int fd, uid_t uid, const char *stage) {
    struct stat st;
    if (fstat(fd, &st) != 0) die(stage, errno);
    if (!S_ISDIR(st.st_mode)) die(stage, ENOTDIR);
    if (st.st_uid != uid) die(stage, EACCES);
    if ((st.st_mode & S_IWOTH) != 0) die(stage, EACCES);
}

/*
 * SELinux exec-context downgrade. Android builds MUST set the app's exec context; failure is
 * fatal. It is written directly to the *host* procfs (/proc/self/attr/exec) before chroot —
 * no libselinux, no guest /sys probing, no guest library loading. Host smoke builds (no
 * __ANDROID__) do not have SELinux and take a separate no-op path, never guest detection.
 */
#ifdef __ANDROID__
static void set_app_execcon(const char *context) {
    if (!context || context[0] == '\0') die("selinux-context", EINVAL);
    if (strchr(context, '\n') != NULL) die("selinux-context", EINVAL);
    int fd = open("/proc/self/attr/exec", O_WRONLY | O_CLOEXEC);
    if (fd < 0) die("selinux-attr-open", errno);
    size_t len = strlen(context);
    ssize_t w = write(fd, context, len);
    if (w < 0 || (size_t)w != len) die("selinux-attr-write", errno);
    close(fd);
}
#else
static void set_app_execcon(const char *context) {
    (void)context; /* host smoke: no SELinux; never probe the guest for it */
}
#endif

/* Create an empty regular file (the bind-mount target for a host device). */
static void empty_file(const char *path) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) die("stage-file", errno);
    close(fd);
}

/*
 * Build a minimal /dev in a tmpfs inside this private namespace (masking /mnt), then bind it
 * recursively onto the fd-pinned guest /dev. Host /dev device files are individually MS_BIND'd
 * onto empty files — no mknod, so device access works and labels stay valid. Never exposes the
 * phone's real /dev, /data, /sys or sdcard.
 */
static void build_dev_staging(int guest_dev_fd) {
    int mntfd = open("/mnt", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (mntfd < 0) die("open-mnt", errno);
    char target[64];
    fd_path(target, sizeof target, mntfd);
    if (mount("tmpfs", target, "tmpfs", MS_NOSUID, "mode=0755") != 0)
        die("mount-mnt", errno);
    close(mntfd);

    static const char *const devdir = "/mnt/dev";
    if (mkdir(devdir, 0755) != 0 && errno != EEXIST) die("mkdir-dev", errno);

    static const char *const nodes[] = {"null", "zero", "full", "random", "urandom"};
    for (size_t i = 0; i < sizeof nodes / sizeof *nodes; i++) {
        char dst[64], src[64];
        snprintf(dst, sizeof dst, "%s/%s", devdir, nodes[i]);
        snprintf(src, sizeof src, "/dev/%s", nodes[i]);
        empty_file(dst);
        if (mount(src, dst, NULL, MS_BIND, NULL) != 0) die("bind-dev-node", errno);
    }

    struct link { const char *name, *to; };
    static const struct link links[] = {
        {"fd", "/proc/self/fd"}, {"stdin", "/proc/self/fd/0"},
        {"stdout", "/proc/self/fd/1"}, {"stderr", "/proc/self/fd/2"},
        {"ptmx", "pts/ptmx"},
    };
    for (size_t i = 0; i < sizeof links / sizeof *links; i++) {
        char p[64];
        snprintf(p, sizeof p, "%s/%s", devdir, links[i].name);
        unlink(p);
        if (symlink(links[i].to, p) != 0) die("symlink-dev", errno);
    }

    char shm[64];
    snprintf(shm, sizeof shm, "%s/shm", devdir);
    if (mkdir(shm, 0777) != 0 && errno != EEXIST) die("mkdir-shm", errno);
    if (mount("tmpfs", shm, "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777") != 0)
        die("mount-shm", errno);

    /* Optional fresh devpts; never bind the host's pts. Missing support is not fatal. */
    char pts[64];
    snprintf(pts, sizeof pts, "%s/pts", devdir);
    if (mkdir(pts, 0755) != 0 && errno != EEXIST) die("mkdir-pts", errno);
    if (mount("devpts", pts, "devpts", MS_NOSUID | MS_NOEXEC,
              "newinstance,ptmxmode=0666,mode=0620") != 0)
        warn_stage("devpts-unavailable", errno);

    fd_path(target, sizeof target, guest_dev_fd);
    if (mount(devdir, target, NULL, MS_BIND | MS_REC, NULL) != 0) die("bind-dev", errno);
    /* The staging tmpfs stays mounted at /mnt only inside this private namespace; it is
     * invisible after chroot and torn down with the process. */
}

/* Mount a private, read-only proc on the fd-pinned guest /proc. */
static void mount_proc(int rootfs_fd) {
    int procfd = open_dir_at(rootfs_fd, "proc");
    if (procfd < 0) die("open-proc", errno);
    struct stat st;
    if (fstat(procfd, &st) != 0) die("stat-proc", errno);
    if (!S_ISDIR(st.st_mode)) die("stat-proc", ENOTDIR);
    char target[64];
    fd_path(target, sizeof target, procfd);
    if (mount("proc", target, "proc", MS_RDONLY | MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL) != 0)
        die("mount-proc", errno);
    close(procfd);
}

/* New kernels close a whole range at once. The fallback covers the full limit, too. */
static void close_fds_except(int keep) {
#ifdef SYS_close_range
    int below = keep <= 3 || syscall(SYS_close_range, 3u, (unsigned)keep - 1, 0u) == 0;
    if (below && syscall(SYS_close_range, keep < 3 ? 3u : (unsigned)keep + 1, ~0u, 0u) == 0) return;
#endif
    long max = sysconf(_SC_OPEN_MAX);
    if (max < 0) die("fd-limit", errno);
    for (long i = 3; i < max; ++i) if (i != keep) close((int)i);
}

static void verify_zero_caps(void) {
    struct ch_cap_header hdr = {CH_CAP_VERSION_3, 0};
    struct ch_cap_data data[2] = {{0, 0, 0}, {0, 0, 0}};
    if (syscall(SYS_capget, &hdr, data) != 0) die("capget", errno);
    if (data[0].effective || data[0].permitted || data[0].inheritable ||
        data[1].effective || data[1].permitted || data[1].inheritable)
        die("cap-not-zero", EPERM);
}

static void drop_privileges(uid_t uid) {
    gid_t gid = uid; /* gid == appUid; never taken from appdata.st_gid */
    gid_t groups[1] = {AID_INET};
    if (setgroups(1, groups) != 0) die("setgroups", errno);
    if (setresgid(gid, gid, gid) != 0) die("setresgid", errno);
    if (setresuid(uid, uid, uid) != 0) die("setresuid", errno);
    if (getuid() != uid || geteuid() != uid || getgid() != gid || getegid() != gid)
        die("verify-ids", EPERM);
    if (setuid(0) == 0 || seteuid(0) == 0 || setgid(0) == 0) die("privilege-regain", EPERM);
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) die("no-new-privs", errno);
    /* setresuid clears effective/permitted on ordinary Linux configurations; explicitly
     * clear the inheritable set as well, then verify all three irrespective of securebits. */
    struct ch_cap_header hdr = {CH_CAP_VERSION_3, 0};
    struct ch_cap_data zero[2] = {{0, 0, 0}, {0, 0, 0}};
    if (syscall(SYS_capset, &hdr, zero) != 0) die("capset", errno);
    verify_zero_caps();
    if (prctl(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0) != 1) die("nnp-verify", EPERM);
}

/* The guest process: set exec context, stage /dev+/proc, chroot, drop, exec. Never returns. */
static _Noreturn void guest_exec(int rootfs_fd, uid_t uid, const char *selinux_context,
                                 char **guest_argv) {
    if (sigprocmask(SIG_SETMASK, &original_mask, NULL) != 0) die("guest-sigmask", errno);
    /* 1. SELinux exec context via host procfs, before chroot, while still root. */
    set_app_execcon(selinux_context);

    /* 2. Open the trusted host /dev/null for the guest's stdin before chroot. */
    int devnull = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (devnull < 0) die("open-devnull", errno);

    /* 3. Minimal /dev (tmpfs + host device binds) and read-only /proc, both fd-pinned. */
    int devfd = open_dir_at(rootfs_fd, "dev");
    if (devfd < 0) die("open-dev", errno);
    build_dev_staging(devfd);
    close(devfd);
    mount_proc(rootfs_fd);

    /* 4. Enter the rootfs from the pinned fd; a rename/symlink cannot redirect this. */
    if (fchdir(rootfs_fd) != 0) die("fchdir-rootfs", errno);
    if (chroot(".") != 0) die("chroot", errno);
    if (chdir("/") != 0) die("chdir-after-chroot", errno);

    /* 5. Guest stdin = trusted host /dev/null (opened above); then close host fds. */
    if (devnull != 0) {
        if (dup2(devnull, 0) < 0) die("dup-stdin", errno);
        close(devnull);
    }
    close_fds_except(-1);

    /* 6. Drop to the app identity; verify caps/ids/no_new_privs. */
    drop_privileges(uid);

    /* 7. cwd as the unprivileged uid, then exec the guest program. */
    if (chdir("/root") != 0) die("chdir-root", errno);
    static char *empty_env[] = {NULL};
    execve(guest_argv[0], guest_argv, empty_env);
    die("execve", errno);
}

static int exit_code_from(int status) {
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 1;
}

/* PID 1 of the new namespace: fork the guest, reap everything, propagate the guest code. */
static _Noreturn void reaper_main(int read_fd, int rootfs_fd, uid_t uid,
                                  const char *selinux_context, char **guest_argv) {
    /* Adopt grandchildren whose parent dies (with no PID namespace they would otherwise be
     * reparented outside our group) so waitpid(-1) below reaps them. */
    (void)prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0);
    pid_t main_child = fork();
    if (main_child < 0) die("fork-guest", errno);
    if (main_child == 0) {
        close(read_fd); /* the guest must not hold the lifetime read end */
        guest_exec(rootfs_fd, uid, selinux_context, guest_argv);
        /* not reached */
    }
    /* Monitoring process: shed the app-data fd and every other host fd, then drop root/caps;
     * it needs no mount and stays non-dumpable so the guest cannot reach host / through
     * /proc/1/root under the shared uid. */
    close(rootfs_fd);
    close_fds_except(read_fd);
    drop_privileges(uid);
    if (prctl(PR_SET_DUMPABLE, 0, 0, 0, 0) != 0) die("non-dumpable", errno);
    for (;;) {
        int status;
        pid_t w;
        while ((w = waitpid(-1, &status, WNOHANG)) > 0)
            if (w == main_child) _exit(exit_code_from(status)); /* guest done -> propagate */
        if (w < 0 && errno == ECHILD) _exit(0);
        struct pollfd p;
        p.fd = read_fd;
        p.events = POLLIN;
        p.revents = 0;
        int pr = ppoll(&p, 1, NULL, &wait_mask);
        if (pr < 0 && errno != EINTR) _exit(70);
        if (pr > 0 && (p.revents & (POLLIN | POLLHUP | POLLERR))) {
            char b;
            ssize_t n = read(read_fd, &b, 1);
            if (n <= 0) {
                /* Lifetime owner gone: SIGKILL our whole process group (guest + descendants),
                 * which also terminates this reaper; the parent reaps it. */
                kill(-getpgrp(), SIGKILL);
                _exit(0);
            }
        }
    }
}

static void on_signal(int signo) {
    (void)signo;
    g_stop = 1;
}

static int open_app_rootfs(const char *app_data, uid_t uid) {
    /* Resolve and owner-check appDataDir -> files -> runtime -> rootfs; pin the rootfs by fd. */
    int app_fd = open_abs_dir_nofollow(app_data);
    if (app_fd < 0) die("appdata-open", errno);
    require_dir_owned_by(app_fd, uid, "appdata-owner");
    int files_fd = open_dir_at(app_fd, "files");
    if (files_fd < 0) die("open-files", errno);
    require_dir_owned_by(files_fd, uid, "files-owner");
    int runtime_fd = open_dir_at(files_fd, "runtime");
    if (runtime_fd < 0) die("open-runtime", errno);
    require_dir_owned_by(runtime_fd, uid, "runtime-owner");
    int rootfs_fd = open_dir_at(runtime_fd, "rootfs");
    if (rootfs_fd < 0) die("open-rootfs", errno);
    require_dir_owned_by(rootfs_fd, uid, "rootfs-owner");
    close(files_fd);
    close(runtime_fd);
    close(app_fd);

    return rootfs_fd;
}

int main(int argc, char **argv) {
    static char *empty_env[] = {NULL};
    environ = empty_env; /* clear the host environment at entry */

    if (argc < 6) die("argv", EINVAL);
    const char *app_data = argv[1];
    const char *uid_arg = argv[2];
    const char *selinux_context = argv[3];
    char **guest_argv = &argv[4];
    if (strcmp(guest_argv[0], "/usr/bin/env") != 0 || strcmp(guest_argv[1], "-i") != 0)
        die("guest-argv", EINVAL);

    errno = 0;
    char *end = NULL;
    unsigned long uid_ul = strtoul(uid_arg, &end, 10);
    if (errno != 0 || end == uid_arg || (end && *end != '\0') || uid_ul == 0 || uid_ul > 0x7fffffffUL)
        die("uid", EINVAL);
    uid_t uid = (uid_t)uid_ul;

    /* Validate before any privileged setup; pin this exact tree across unshare. */
    int original_root = open_app_rootfs(app_data, uid);

    /* Lifetime pipe: outer alone keeps the CLOEXEC write end. */
    int lifetime[2];
    if (pipe2(lifetime, O_CLOEXEC) != 0) die("pipe", errno);

    /* Private mount namespace only. No PID namespace: this Android kernel disables
     * CLONE_NEWPID (unshare returns EINVAL), so isolation uses the mount ns plus a dedicated
     * process group (setpgid on the reaper) with a child subreaper, torn down via killpg. */
    if (unshare(CLONE_NEWNS) != 0) die("unshare-mount", errno);
    if (mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) != 0) die("mount-private", errno);
    /* An fd opened before CLONE_NEWNS names a mount in the previous namespace.
     * Mounting on /proc/self/fd/<that fd> returns EINVAL (or misses our new mounts).
     * Walk again in the private tree, without following links, and match the pinned inode. */
    int rootfs_fd = open_app_rootfs(app_data, uid);
    struct stat before, after;
    if (fstat(original_root, &before) != 0 || fstat(rootfs_fd, &after) != 0) die("rootfs-stat", errno);
    if (before.st_dev != after.st_dev || before.st_ino != after.st_ino) die("rootfs-replaced", ESTALE);
    close(original_root);

    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_signal;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0; /* no SA_RESTART: interrupt poll() so the loop sees g_stop */
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGHUP, &sa, NULL);
    sa.sa_handler = child_changed;
    if (sigaction(SIGCHLD, &sa, NULL) != 0) die("sigaction", errno);
    sigset_t guarded;
    sigemptyset(&guarded);
    sigaddset(&guarded, SIGCHLD);
    sigaddset(&guarded, SIGTERM);
    sigaddset(&guarded, SIGINT);
    sigaddset(&guarded, SIGHUP);
    if (sigprocmask(SIG_BLOCK, &guarded, &original_mask) != 0) die("sigmask", errno);
    wait_mask = original_mask;
    sigdelset(&wait_mask, SIGCHLD);
    sigdelset(&wait_mask, SIGTERM);
    sigdelset(&wait_mask, SIGINT);
    sigdelset(&wait_mask, SIGHUP);


    pid_t pid1 = fork();
    if (pid1 < 0) die("fork", errno);
    if (pid1 == 0) {
        close(lifetime[1]);
        /* Leader of a fresh process group: the whole guest subtree inherits this pgid, so a
         * single killpg(-pid1) can SIGKILL all of it without a PID namespace. */
        if (setpgid(0, 0) != 0) die("setpgid-reaper", errno);
        reaper_main(lifetime[0], rootfs_fd, uid, selinux_context, guest_argv);
        /* not reached */
    }
    /* Also set it from the parent to close the race before teardown can run (ignore benign
     * EACCES/ESRCH from the child having already done so or exited). */
    (void)setpgid(pid1, pid1);
    close(lifetime[0]);
    close(rootfs_fd);
    close_fds_except(lifetime[1]); /* shed inherited host fds; keep only the lifetime write end */
    /* Monitoring process: no mount here either, so drop root/caps; stays non-dumpable. */
    drop_privileges(uid);
    if (prctl(PR_SET_DUMPABLE, 0, 0, 0, 0) != 0) die("non-dumpable", errno);

    /* Supervisor liveness: stdin open => running; discard its bytes. */
    int status = 0;
    for (;;) {
        if (g_stop) break;
        struct pollfd p;
        p.fd = 0;
        p.events = POLLIN;
        p.revents = 0;
        pid_t previous = waitpid(pid1, &status, WNOHANG);
        if (previous == pid1) { kill(-pid1, SIGKILL); return exit_code_from(status); }
        int pr = ppoll(&p, 1, NULL, &wait_mask);
        pid_t w = waitpid(pid1, &status, WNOHANG);
        if (w == pid1) {
            close(lifetime[1]);
            kill(-pid1, SIGKILL);
            return exit_code_from(status);
        }
        if (pr > 0 && (p.revents & (POLLIN | POLLHUP | POLLERR))) {
            char buf[256];
            ssize_t n = read(0, buf, sizeof buf);
            if (n <= 0) break; /* EOF: teardown */
        } else if (pr < 0 && errno != EINTR) {
            break;
        }
    }

    /* Teardown: close the lifetime write end (the reaper then SIGKILLs its process group),
     * and independently killpg the whole group so nothing in the guest subtree survives. */
    close(lifetime[1]);
    int ws = 0;
    pid_t w;
    for (int i = 0; i < 100; i++) { /* up to ~10s */
        w = waitpid(pid1, &ws, WNOHANG);
        if (w == pid1) { kill(-pid1, SIGKILL); return exit_code_from(ws); }
        struct pollfd q;
        q.fd = -1;
        q.events = 0;
        q.revents = 0;
        poll(&q, 1, 100);
    }
    kill(-pid1, SIGKILL);   /* whole process group */
    waitpid(pid1, &ws, 0);
    kill(-pid1, SIGKILL);   /* sweep any group members left after the leader exited */
    return 0;
}
