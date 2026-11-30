#!/usr/bin/env bash
# Host-side smoke tests for the kernel-chroot launcher (runtime/kernel-chroot/src/dshchroot.c).
#
# Non-privileged checks (argument / path validation) always run. The real containment checks
# (chroot, uid/gid drop, zero caps + no_new_privs, /dev staging, PID-namespace teardown after
# stdin EOF and after SIGKILL of the outer process) need the host to be root WITH CAP_SYS_ADMIN
# (mount + PID namespace) and mknod-free device binds. When that is unavailable the script
# prints an explicit SKIP and exits 0 — unless REQUIRE_PRIVILEGED=1, in which case a missing
# capability is a hard failure (so CI never silently skips).
#
#   bash runtime/tests/kernel-chroot/run.sh
#   REQUIRE_PRIVILEGED=1 bash runtime/tests/kernel-chroot/run.sh   # CI gate
set -uo pipefail

HERE="$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(CDPATH= cd -- "$HERE/../../.." && pwd)"
SRC="$ROOT/runtime/kernel-chroot/src/dshchroot.c"
TMP="$(mktemp -d)"
FEEDER=""
OUTER=""
cleanup() { [ -n "$FEEDER" ] && kill "$FEEDER" 2>/dev/null; [ -n "$OUTER" ] && kill -9 "$OUTER" 2>/dev/null; rm -rf "$TMP"; }
trap cleanup EXIT

fail=0
skip=0
ok() { printf 'ok   - %s\n' "$*"; }
bad() { printf 'FAIL - %s\n' "$*"; fail=$((fail + 1)); }
sk() { printf 'SKIP - %s\n' "$*"; skip=$((skip + 1)); }
done_() { printf 'RESULT: skip=%d fail=%d\n' "$skip" "$fail"; [ "$fail" -eq 0 ]; }

if ! command -v gcc >/dev/null 2>&1; then
    if [ "${REQUIRE_PRIVILEGED:-0}" = 1 ]; then bad "no host C compiler (gcc)"; else sk "no host C compiler (gcc)"; fi
    done_; exit $?
fi

BIN="$TMP/dshchroot"
if ! gcc -std=c11 -O2 -Wall -Wextra -Werror -D_GNU_SOURCE -o "$BIN" "$SRC" 2>"$TMP/build.err"; then
    bad "host compile of dshchroot.c"
    sed 's/^/     /' "$TMP/build.err"
    done_; exit 1
fi
ok "host compile of dshchroot.c (no warnings)"

# --- Non-privileged: argument / path validation (fails before any namespace syscall) ---
run_case() {
    local desc="$1" want="$2"; shift 2
    local out rc
    out=$("$@" 2>&1); rc=$?
    if [ "$rc" -ne 0 ] && printf '%s' "$out" | grep -q "$want"; then ok "$desc"; else bad "$desc (rc=$rc out=[$out])"; fi
}
run_case "reject too few args"        "dshchroot: argv"          "$BIN"
run_case "reject non-env guest argv"  "dshchroot: guest-argv"    "$BIN" /tmp 1000 "u:r:untrusted_app:s0" /bin/sh -i
run_case "reject wrong second token"   "dshchroot: guest-argv"    "$BIN" /tmp 1000 "u:r:untrusted_app:s0" /usr/bin/env --not-i
run_case "reject '..' in app dir"     "dshchroot: appdata-open"  "$BIN" "/tmp/../etc" 1000 "u:r:untrusted_app:s0" /usr/bin/env -i
run_case "reject missing app dir"     "dshchroot: appdata-open"  "$BIN" "/nonexistent-dshchroot-xyz" 1000 "u:r:untrusted_app:s0" /usr/bin/env -i
run_case "reject non-numeric uid"     "dshchroot: uid"           "$BIN" /tmp notanumber "u:r:untrusted_app:s0" /usr/bin/env -i

# --- Privileged gate ---
have_priv=0
if [ "$(id -u)" = 0 ] && unshare -m -p -f true 2>/dev/null; then have_priv=1; fi
if [ "$have_priv" != 1 ]; then
    if [ "${REQUIRE_PRIVILEGED:-0}" = 1 ]; then
        bad "privileged tests required but no root+CAP_SYS_ADMIN (mount + PID namespace) here"
    else
        sk "privileged tests need root + CAP_SYS_ADMIN (mount + PID namespace); not available here"
    fi
    done_; exit $?
fi

# Static guest stub, used as rootfs /usr/bin/env. It prints uid/gid/cwd, cap/nnp state, and
# /dev/{null,urandom} results. With arg "hold" it forks a child and stays alive so teardown can
# be observed on a running tree.
cat >"$TMP/stub.c" <<'C'
#define _GNU_SOURCE
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>
static int devnull_test(void) {
    int w_ok = 0, r_ok = 0, u_ok = 0;
    int fd = open("/dev/null", O_WRONLY);
    if (fd >= 0) { w_ok = (write(fd, "x", 1) == 1); close(fd); }
    fd = open("/dev/null", O_RDONLY);
    if (fd >= 0) { char c; r_ok = (read(fd, &c, 1) == 0); close(fd); }
    fd = open("/dev/urandom", O_RDONLY);
    if (fd >= 0) { unsigned int v; u_ok = (read(fd, &v, 4) == 4); close(fd); }
    printf("devnull_w=%d devnull_r=%d urandom=%d\n", w_ok, r_ok, u_ok);
    return 0;
}
int main(int argc, char **argv) {
    int hold = 0;
    for (int i = 1; i < argc; i++) if (strcmp(argv[i], "hold") == 0) hold = 1;
    char cwd[4096];
    if (!getcwd(cwd, sizeof cwd)) strcpy(cwd, "?");
    printf("uid=%d\ngid=%d\npid=%d\ncwd=%s\n", (int)getuid(), (int)getgid(), (int)getpid(), cwd);
    FILE *f = fopen("/etc/hostname", "r");
    if (f) { char b[128] = {0}; if (fgets(b, sizeof b, f)) printf("hostname=%s", b); fclose(f); }
    else printf("hostname=<none>\n");
    f = fopen("/proc/self/status", "r");
    if (f) {
        char line[256];
        while (fgets(line, sizeof line, f))
            if (!strncmp(line, "CapInh:", 7) || !strncmp(line, "CapPrm:", 7) ||
                !strncmp(line, "CapEff:", 7) || !strncmp(line, "NoNewPrivs:", 11)) printf("%s", line);
        fclose(f);
    }
    devnull_test();
    fflush(stdout);
    if (hold) {
        pid_t c = fork();
        if (c == 0) { sleep(120); _exit(0); }
        printf("childpid=%d\nREADY\n", (int)c);
        fflush(stdout);
        sleep(120);
    }
    return 0;
}
C
if ! gcc -static -O2 -o "$TMP/stub" "$TMP/stub.c" 2>"$TMP/stub.err"; then
    if [ "${REQUIRE_PRIVILEGED:-0}" = 1 ]; then bad "cannot build static guest stub"; else sk "cannot build a static guest stub (static libc unavailable)"; fi
    done_; exit $?
fi

TUID=12345
CTX="u:r:untrusted_app:s0"
APP="$TMP/app"
make_rootfs() {
    rm -rf "$1"
    mkdir -p "$1/files/runtime/rootfs/usr/bin" "$1/files/runtime/rootfs/etc" \
             "$1/files/runtime/rootfs/proc" "$1/files/runtime/rootfs/dev" "$1/files/runtime/rootfs/root"
    cp "$TMP/stub" "$1/files/runtime/rootfs/usr/bin/env"
    chmod 0755 "$1/files/runtime/rootfs/usr/bin/env"
    printf 'guest-only-%s\n' "$RANDOM$RANDOM" >"$1/files/runtime/rootfs/etc/hostname"
}
make_rootfs "$APP"
chown -R "$TUID:$TUID" "$APP"

# Fast run: guest prints and exits; feeder keeps stdin open so teardown is not triggered early.
run_fast() { # $1 out  $2 err
    local out="$1" err="$2" fifo="$TMP/f.$RANDOM"
    mkfifo "$fifo"
    sleep 60 >"$fifo" & FEEDER=$!
    "$BIN" "$APP" "$TUID" "$CTX" /usr/bin/env -i <"$fifo" >"$out" 2>"$err" & OUTER=$!
    local i; for i in $(seq 1 200); do kill -0 "$OUTER" 2>/dev/null || break; sleep 0.1; done
    wait "$OUTER"; local rc=$?
    kill "$FEEDER" 2>/dev/null; FEEDER=""; OUTER=""; rm -f "$fifo"
    return $rc
}

# A: containment — cwd=/root, app uid/gid, zero CapInh/Prm/Eff, no_new_privs, guest /dev+etc.
if run_fast "$TMP/a.out" "$TMP/a.err"; then
    o="$(cat "$TMP/a.out")"
    good=1
    printf '%s' "$o" | grep -qx "uid=$TUID" || good=0
    printf '%s' "$o" | grep -qx "gid=$TUID" || good=0
    printf '%s' "$o" | grep -qx "cwd=/root" || good=0
    printf '%s' "$o" | grep -q "^hostname=guest-only-" || good=0
    printf '%s' "$o" | grep -qx "devnull_w=1 devnull_r=1 urandom=1" || good=0
    printf '%s' "$o" | grep -Eq '^CapInh:[[:space:]]*0+$' || good=0
    printf '%s' "$o" | grep -Eq '^CapPrm:[[:space:]]*0+$' || good=0
    printf '%s' "$o" | grep -Eq '^CapEff:[[:space:]]*0+$' || good=0
    printf '%s' "$o" | grep -Eq '^NoNewPrivs:[[:space:]]*1$' || good=0
    if [ "$good" = 1 ]; then ok "chroot cwd=/root, uid/gid=$TUID, caps=0, nnp=1, guest /dev+etc"; else bad "containment/uid/caps/dev (out=[$o] err=[$(cat "$TMP/a.err")])"; fi
else
    bad "fast guest run failed (err=[$(cat "$TMP/a.err" 2>/dev/null)])"
fi

# Marker scanner: count host-visible processes whose cmdline carries $1.
MARK="DSHCHROOT_SMOKE_$$_$RANDOM"
count_marker() {
    local n=0 f
    for f in /proc/[0-9]*/cmdline; do
        if tr '\0' ' ' <"$f" 2>/dev/null | grep -q -- "$1"; then n=$((n + 1)); fi
    done
    printf '%s' "$n"
}

# Teardown scenario: start a "hold" guest (forks a child, stays alive); when it is really
# running, trigger teardown; then require every marked process to disappear.
teardown_case() { # $1 = "eof" | "sigkill"  $2 = description
    local mode="$1" desc="$2" fifo="$TMP/h.$RANDOM"
    local out="$TMP/h.out" err="$TMP/h.err"
    rm -f "$out" "$err"
    mkfifo "$fifo"
    sleep 120 >"$fifo" & FEEDER=$!
    "$BIN" "$APP" "$TUID" "$CTX" /usr/bin/env -i hold "MARK=$MARK" <"$fifo" >"$out" 2>"$err" & OUTER=$!
    local i
    for i in $(seq 1 200); do grep -q "childpid=" "$out" 2>/dev/null && break; sleep 0.1; done
    if ! grep -q "childpid=" "$out" 2>/dev/null; then
        bad "$desc: guest never started (out=[$(cat "$out" 2>/dev/null)] err=[$(cat "$err" 2>/dev/null)])"
        kill -9 "$OUTER" 2>/dev/null; kill "$FEEDER" 2>/dev/null; FEEDER=""; OUTER=""; rm -f "$fifo"; return
    fi
    local alive; alive=$(count_marker "$MARK")
    if [ "$alive" -ge 2 ]; then ok "$desc: guest tree live before teardown (marked procs=$alive)"; else bad "$desc: expected >=2 marked procs, got $alive"; fi
    if [ "$mode" = eof ]; then
        kill "$FEEDER" 2>/dev/null; FEEDER=""   # close stdin write end -> EOF
    else
        kill -9 "$OUTER" 2>/dev/null             # SIGKILL the outer/supervisor process
    fi
    local gone=0
    for i in $(seq 1 120); do [ "$(count_marker "$MARK")" = 0 ] && { gone=1; break; }; sleep 0.1; done
    if [ "$gone" = 1 ]; then ok "$desc: all marked processes gone after teardown"; else bad "$desc: marked processes survived ($(count_marker "$MARK") left)"; fi
    kill -9 "$OUTER" 2>/dev/null; kill "$FEEDER" 2>/dev/null; FEEDER=""; OUTER=""; rm -f "$fifo"
}
teardown_case eof    "stdin EOF teardown"
teardown_case sigkill "SIGKILL supervisor teardown"

# Refuse a symlinked rootfs (O_NOFOLLOW on the final component).
APP2="$TMP/app2"
rm -rf "$APP2"; mkdir -p "$APP2/files/runtime"
ln -s / "$APP2/files/runtime/rootfs"
chown -R "$TUID:$TUID" "$APP2"
out=$("$BIN" "$APP2" "$TUID" "$CTX" /usr/bin/env -i </dev/null 2>&1); rc=$?
if [ "$rc" -ne 0 ] && printf '%s' "$out" | grep -q "dshchroot: open-rootfs"; then ok "refuses symlinked rootfs"; else bad "symlinked rootfs not refused (rc=$rc out=[$out])"; fi

# Refuse when appDataDir owner != appUid.
out=$("$BIN" "$APP" $((TUID + 1)) "$CTX" /usr/bin/env -i </dev/null 2>&1); rc=$?
if [ "$rc" -ne 0 ] && printf '%s' "$out" | grep -q "dshchroot: appdata-owner"; then ok "refuses appDataDir owner != appUid"; else bad "owner mismatch not refused (rc=$rc out=[$out])"; fi

done_; exit $?
