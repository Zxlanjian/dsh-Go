# kernel-chroot — minimal real `chroot(2)` launcher (libdshchroot.so)

A one-shot, root-only native helper that starts the DSH Go local engine inside a real kernel
`chroot(2)` rooted at the app's own runtime. The engine uses the app's uid/gid but
keeps the launcher's SELinux domain; this backend is not a sandbox for untrusted code.
It is started **once** by the dedicated, already-authorized **Shizuku root UserService**
interface. It does **not** escalate privileges, set setuid bits or capabilities, use
`su`/`rootd`, install any daemon, or touch phone control. Host root code never runs a guest
program.

> PRoot/tawcroot emulate a root in user space; this helper does the real `chroot(2)` — but only
> after it has pinned the target rootfs by fd, made the mount namespace private,
> dropped to the app identity, and verified it cannot return to root.

## ABI contract (fixed)

```
argv = [ libdshchroot.so,
         appDataDir,              # absolute canonical app data dir, e.g. /data/user/0/<pkg>
         appUidDecimal,           # the app's uid, decimal
         appSELinuxContext,       # retained for ABI compatibility; not applied by the helper
         "/usr/bin/env", "-i",    # argv[4] MUST be "/usr/bin/env" and argv[5] MUST be "-i"
         ...guest argv... ]

rootfs = appDataDir + "/files/runtime/rootfs"
```

* `appDataDir`, uid and SELinux context are supplied by the trusted Shizuku service from its
  own package and the Binder caller's `/proc` label. The helper re-opens `appDataDir` one
  component at a time with `O_NOFOLLOW`, and `fstat`s that `appDataDir`, `files`, `runtime`
  and `rootfs` are all owned by `appUid` and not world-writable, before pinning `rootfs` by fd.
  It never trusts the path. The launcher does not use the passed label for an exec transition.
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

## Process topology (outer / reaper / guest)

* **Outer** validates and pins the app-owned rootfs, creates a private mount namespace,
  and creates a lifetime pipe. The outer keeps only the pipe's write end after forking
  the reaper; both monitors drop to the app uid/gid and discard capabilities.
* **Reaper** leads a dedicated process group and acts as child subreaper. It forks the
  guest and observes the lifetime pipe and guest exit. It is not PID 1.
* **Guest** stages a minimal `/dev` and mounts a read-only `/proc` inside the pinned rootfs.
  It enters `chroot(2)`, closes host descriptors, drops to app uid/gid, verifies zero
  CapEff/CapPrm/CapInh and `no_new_privs=1`, and then execs the guest entry point.

## Teardown

Closing stdin or losing the outer closes the lifetime pipe. The reaper and outer use the
owned process group for cleanup; this is not kernel-wide PID-namespace teardown and does not
cover processes that have left the group. There is no killing by process name.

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
host is **root with `CAP_SYS_ADMIN`** (mount namespace); otherwise the script prints an
explicit `SKIP` and exits 0, unless `REQUIRE_PRIVILEGED=1` makes that a hard failure. The
privileged tests build a static guest stub, wait until the guest has really started and forked a
child, then trigger teardown both by closing stdin and by `SIGKILL`ing the outer, and require
every marked process in that test group to disappear; they also assert `cwd=/root`, uid/gid == appUid, `/dev/null`
read/write and `/dev/urandom`, and zero CapInh/CapPrm/CapEff with `NoNewPrivs=1`.

## Known limitations / requirements

* The launcher needs the already-authorized Shizuku UserService to run as uid 0 with
  mount and chroot capabilities. Failure to create the mount namespace or mount the
  required filesystems stops startup.
* There is no PID namespace, so the read-only `/proc` still reflects the host PID view,
  subject to system policy. Mount isolation does not imply process isolation.
* The engine retains the startup SELinux domain instead of transitioning to the app domain.
  UID/capability dropping and `no_new_privs` remain in force, but these do not supply a
  separate SELinux boundary. Use this experimental backend only with trusted workloads.
* No sdcard/`/data`/`/sys`/full-`/dev` mount, no host `pts`, no networking setup; DNS/resolv and
  other guest configuration live inside the rootfs.
* The launcher is a packaging convenience named `libdshchroot.so`; it is an executable ELF. The
  caller must exec it from an executable location (extracted nativeLibraryDir or an
  exec-permitted path chosen by the root service).
