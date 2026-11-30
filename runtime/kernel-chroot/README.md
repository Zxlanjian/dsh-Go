# kernel-chroot — minimal real `chroot(2)` launcher (libdshchroot.so)

A one-shot, root-only native helper that starts the DSH Go local engine inside a real kernel
`chroot(2)` rooted at the app's own runtime, using the app's own uid/gid and SELinux context.
It is started **once** by the dedicated, already-authorized **Shizuku root UserService**
interface. It does **not** escalate privileges, set setuid bits or capabilities, use
`su`/`rootd`, install any daemon, or touch phone control. Host root code never runs a guest
program.

> PRoot/tawcroot emulate a root in user space; this helper does the real `chroot(2)` — but only
> after it has pinned the target rootfs by fd, isolated itself in private mount/PID namespaces,
> dropped to the app identity, and verified it cannot return to root.

## ABI contract (fixed)

```
argv = [ libdshchroot.so,
         appDataDir,              # absolute canonical app data dir, e.g. /data/user/0/<pkg>
         appUidDecimal,           # the app's uid, decimal
         appSELinuxContext,       # the app's SELinux context, e.g. u:r:untrusted_app:s0:c...
         "/usr/bin/env", "-i",    # argv[4] MUST be "/usr/bin/env" and argv[5] MUST be "-i"
         ...guest argv... ]

rootfs = appDataDir + "/files/runtime/rootfs"
```

* `appDataDir`, uid and SELinux context are supplied by the trusted Shizuku service from its
  own package and the Binder caller's `/proc` label. The helper re-opens `appDataDir` one
  component at a time with `O_NOFOLLOW`, and `fstat`s that `appDataDir`, `files`, `runtime`
  and `rootfs` are all owned by `appUid` and not world-writable, before pinning `rootfs` by fd.
  It never trusts the path.
* `appDataDir` must be canonical (`/data/user/0/<pkg>`, **not** the `/data/data` symlink — a
  symlink component is refused).
* The host `environ` is cleared at entry; the guest is exec'd with an empty environment
  (`/usr/bin/env -i VAR=...` inside the rootfs sets what it needs).
* The exec target is `guest_argv[0]` (`/usr/bin/env`), reached after `chroot(".")` so it
  resolves to the guest's own `/usr/bin/env`.

## Pre-created directories required from the (unprivileged) app

The helper must not write into, or resolve symlinks in, an unmounted guest tree as root. The app
therefore only has to pre-create three **real directories** (not symlinks) inside the rootfs:

```
rootfs/proc      (directory)   -> helper mounts a private read-only proc here
rootfs/dev       (directory)   -> helper bind-mounts a minimal staged /dev over it
rootfs/root      (directory)   -> helper chdir()s here as the unprivileged uid before exec
```

`/dev` contents are **not** created by the app. The helper stages them in a fresh `tmpfs`
inside its own private mount namespace (masking `/mnt`): it creates empty files and
`MS_BIND`s the trusted host `/dev/{null,zero,full,random,urandom}` onto them (no `mknod`, so
devices work and SELinux labels stay valid), adds `fd`/`std{in,out,err}` symlinks, a `shm`
tmpfs (`mode=1777`) and an optional fresh `devpts` newinstance (the host `pts` is never
bind-mounted; unsupported devpts prints `warn: devpts-unavailable` and is skipped). The whole
staging dir is then `MS_BIND|MS_REC`'d onto the fd-pinned `rootfs/dev`. The phone's real
`/dev`, `/data`, `/sys` and `sdcard` are never exposed.

## Process topology (outer / PID1 reaper / guest)

* **outer** (host PID namespace, root, this program)
  * validates argv, opens + owner-checks `appDataDir`→`files`→`runtime`→`rootfs`, pins the
    rootfs by fd;
  * `unshare(CLONE_NEWNS)` + `mount(NULL,"/",MS_REC|MS_PRIVATE)`; then `unshare(CLONE_NEWPID)`.
    **A PID namespace is required — fail closed if it cannot be created** (no process-group
    fallback: after `setsid` that leaves stragglers).
  * creates a lifetime pipe, keeping the only **CLOEXEC write end**; forks PID 1; then keeps
    the write end open while stdin (from the supervisor) is open, discarding its bytes.
* **PID 1 reaper** (first fork in the new PID namespace; NOT the guest)
  * closes the write end (so the guest never inherits it), keeps the read end;
  * forks the guest main process, then loops: `poll(read)` for EOF and `waitpid(-1)` to reap
    (including grandchildren reparented to it). When the guest main exits it records the exit
    code and `_exit()`s with it. When PID 1 exits, the kernel SIGKILLs every remaining process
    in the namespace, so the whole engine subtree disappears — no killing by name or PID list.
* **guest** (child of PID 1)
  * writes the app SELinux exec context via the **host** procfs (`/proc/self/attr/exec`) before
    chroot — no libselinux, no guest `/sys`, no guest libraries;
  * opens the trusted host `/dev/null` for the guest's stdin;
  * stages `/dev` and a private read-only `/proc` (both fd-pinned), `fchdir`+`chroot(".")` from
    the pinned rootfs fd, `chdir("/")`, points stdin at `/dev/null`, closes host fds, drops to
    `appUid`/`appGid` (gid == appUid) with only `INTERNET`(3003) added, sets `no_new_privs`,
    **verifies CapEff/CapPrm/CapInh are zero and no_new_privs is 1**, then `chdir("/root")` as
    the unprivileged uid and `execve("/usr/bin/env", guest_argv, {})`.

Neither the outer nor PID 1 performs any mount, so as soon as their fork is done both shed
inherited host fds, drop to `appUid`/`appGid` and zero capabilities, and are marked
non-dumpable; PID 1 is non-dumpable so the guest (same uid) cannot open host `/` through
`/proc/1/root`. Only the guest keeps enough privilege to mount, chroot and then drop.

## Teardown

Closing stdin (EOF from the supervisor), a signal to the outer, or the outer being SIGKILLed
(the kernel closes its fds) closes the lifetime write end. PID 1 sees EOF, `_exit`s, and the
kernel kills every process in the namespace, grandchildren included. The outer waits up to
~10 s for PID 1, then `SIGKILL`s it. Nothing is killed by arbitrary PID or process name.

## Failure output

Fixed, concise stderr lines only — never guest environment or secrets:

```
dshchroot: <stage>: <strerror>
dshchroot: warn: <stage>: <reason>     # non-fatal, e.g. devpts-unavailable
```

## Build

```
python3 runtime/kernel-chroot/build.py --ndk <NDK> --abi arm64-v8a
python3 runtime/kernel-chroot/build.py --ndk <NDK> --abi all        # arm64-v8a + x86_64
```

Needs NDK `28.2.13676358` (as `runtime/kernel-chroot/source.json` pins; shared with
`runtime/tawcroot`). Output: `runtime/out-kernel-chroot/jniLibs/<abi>/libdshchroot.so` plus
`manifest.json`. `runtime/out*/` is already covered by the repo `.gitignore`.

Gradle packages the helper from this `jniLibs` source set in both build variants.

## Host smoke tests

```
bash runtime/tests/kernel-chroot/run.sh
REQUIRE_PRIVILEGED=1 bash runtime/tests/kernel-chroot/run.sh    # CI gate: missing caps => fail
```

Non-privileged tests (argument / path validation) always run. Privileged tests run only when the
host is **root with `CAP_SYS_ADMIN`** (mount + PID namespace); otherwise the script prints an
explicit `SKIP` and exits 0, unless `REQUIRE_PRIVILEGED=1` makes that a hard failure. The
privileged tests build a static guest stub, wait until the guest has really started and forked a
child, then trigger teardown both by closing stdin and by `SIGKILL`ing the outer, and require
every marked process to disappear; they also assert `cwd=/root`, uid/gid == appUid, `/dev/null`
read/write and `/dev/urandom`, and zero CapInh/CapPrm/CapEff with `NoNewPrivs=1`.

## Known limitations / requirements

* Real `chroot(2)` needs real root: it works only when the Shizuku UserService actually runs as
  uid 0 with mount + PID-namespace capability. `unshare`/`mount` denied by SELinux or the kernel
  make startup fail closed (by design).
* On Android the SELinux exec context is always applied; if it cannot be set, startup aborts.
  SELinux and seccomp policy are never modified.
* No sdcard/`/data`/`/sys`/full-`/dev` mount, no host `pts`, no networking setup; DNS/resolv and
  other guest configuration live inside the rootfs.
* The launcher is a packaging convenience named `libdshchroot.so`; it is an executable ELF. The
  caller must exec it from an executable location (extracted nativeLibraryDir or an
  exec-permitted path chosen by the root service).
