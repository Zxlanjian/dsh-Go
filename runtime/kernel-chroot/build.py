#!/usr/bin/env python3
"""Build libdshchroot.so (the real-chroot launcher) for the APK with the project NDK.

Output: runtime/out-kernel-chroot/jniLibs/<abi>/libdshchroot.so (+ manifest.json).
The app packages it via the Android jniLibs source set. Without it the
kernel-chroot launch option reports itself unavailable; nothing else breaks.

The launcher is a normal, dynamic PIE executable linked against Bionic libc (NOT the
freestanding/no-libc style used by tawcroot/build.py): it calls chroot(2), mount(2),
unshare(2), setresuid(2) and friends from libc. It is a one-shot root helper started by
the already-authorized Shizuku root UserService, never a daemon.

Usage:
  python3 runtime/kernel-chroot/build.py --ndk <path> --abi arm64-v8a
  python3 runtime/kernel-chroot/build.py --ndk <path> --abi all
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import struct
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
RUNTIME = HERE.parent
sys.path.insert(0, str(RUNTIME / "lib"))
from rtbuild import Elf  # noqa: E402

SOURCES = ["dshchroot.c"]

# app-only shared libraries the launcher may legitimately depend on.
ALLOWED_NEEDED = {"libc.so", "libdl.so", "libm.so", "liblog.so", "libselinux.so"}

HOSTS = {"linux": "linux-x86_64", "darwin": "darwin-x86_64", "win32": "windows-x86_64"}

COMPILE_FLAGS = [
    "-O2", "-fPIE", "-fstack-protector-strong", "-D_FORTIFY_SOURCE=2",
    "-Wall", "-Wextra", "-Werror",
]
LINK_FLAGS = [
    "-pie", "-fuse-ld=lld", "-Wl,--build-id=sha1",
    "-Wl,-z,relro", "-Wl,-z,now", "-Wl,-soname,libdshchroot.so",
]
LIBS = []  # Bionic libc only; no dlopen, no guest libraries


def sha256(path):
    with Path(path).open("rb") as stream:
        return hashlib.sha256(stream.read()).hexdigest()


def load_source(runtime):
    return json.loads((runtime / "kernel-chroot/source.json").read_text())


def toolchain(ndk, source):
    host = HOSTS.get(sys.platform)
    if host is None or platform.machine().lower() not in ("x86_64", "amd64", "arm64", "aarch64"):
        raise ValueError(f"unsupported build host {sys.platform}/{platform.machine()}")
    ndk = Path(ndk).resolve()
    properties = {}
    for line in (ndk / "source.properties").read_text().splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            properties[key.strip()] = value.strip()
    if properties.get("Pkg.Revision") != source["ndkVersion"]:
        raise ValueError("needs NDK " + source["ndkVersion"])
    binary = ndk / "toolchains/llvm/prebuilt" / host / "bin"
    suffix = ".exe" if sys.platform == "win32" else ""
    tools = {name: binary / (name + suffix) for name in ("clang", "llvm-strip")}
    for name, path in tools.items():
        if not path.is_file():
            raise ValueError("missing NDK tool: " + str(path))
    return tools


def flags_for(source, abi):
    abi_info = source["abis"][abi]
    target = f"--target={abi_info['triple']}{source['androidApi']}"
    compile_flags = [target] + COMPILE_FLAGS
    link_flags = [target] + LINK_FLAGS
    if abi == "arm64-v8a":
        # Android 15 devices may use 16 KiB pages; keep PT_LOAD 16 KiB aligned.
        link_flags += ["-Wl,-z,max-page-size=16384"]
    return compile_flags, link_flags + LIBS


def audit_artifact(path, source, abi):
    data = Path(path).read_bytes()
    elf = Elf(data)
    want = source["abis"][abi]
    if elf.bits != 64:
        raise ValueError(f"{abi}: expected a 64-bit ELF")
    if elf.type not in (2, 3):  # ET_EXEC or ET_DYN (PIE)
        raise ValueError(f"{abi}: expected ET_EXEC or ET_DYN")
    if elf.machine != want["elfMachine"]:
        raise ValueError(f"{abi}: wrong ELF machine {elf.machine}")
    interp = elf.interp()
    if interp != want["interp"]:
        raise ValueError(f"{abi}: PT_INTERP must be {want['interp']}, got {interp!r}")
    needed = set(elf.dyn_strings()["needed"])
    extra = needed - ALLOWED_NEEDED
    if extra:
        raise ValueError(f"{abi}: unexpected DT_NEEDED {sorted(extra)}")
    mode = Path(path).stat().st_mode
    if mode & 0o4000:
        raise ValueError(f"{abi}: artifact must not be setuid")
    return {
        "abi": abi,
        "path": f"jniLibs/{abi}/libdshchroot.so",
        "sha256": hashlib.sha256(data).hexdigest(),
        "bytes": len(data),
        "needed": sorted(needed),
        "interp": interp,
    }


def publish(staged, output):
    previous = output.with_name(output.name + ".previous")
    shutil.rmtree(previous, ignore_errors=True)
    if output.exists():
        os.replace(output, previous)
    try:
        os.replace(staged, output)
    except BaseException:
        if previous.exists() and not output.exists():
            os.replace(previous, output)
        raise
    shutil.rmtree(previous, ignore_errors=True)


def build(runtime, ndk, abis, output=None):
    source = load_source(runtime)
    tools = toolchain(ndk, source)
    src = runtime / "kernel-chroot/src"
    for name in SOURCES:
        if not (src / name).is_file():
            raise ValueError("missing source: " + str(src / name))
    output = output or runtime / "out-kernel-chroot"
    work = runtime / ".work/kernel-chroot"
    work.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="kernel-chroot-", dir=work) as scratch:
        scratch = Path(scratch)
        staged = scratch / "out"
        artifacts = []
        for abi in abis:
            compile_flags, link_flags = flags_for(source, abi)
            objects = scratch / "obj" / abi
            objects.mkdir(parents=True)
            object_paths = []
            for name in SOURCES:
                obj = objects / (Path(name).name + ".o")
                subprocess.run([str(tools["clang"]), *compile_flags, "-c", str(src / name), "-o", str(obj)],
                               check=True)
                object_paths.append(str(obj))
            artifact = staged / "jniLibs" / abi / "libdshchroot.so"
            artifact.parent.mkdir(parents=True)
            subprocess.run([str(tools["clang"]), *link_flags, *object_paths, "-o", str(artifact)],
                           check=True)
            subprocess.run([str(tools["llvm-strip"]), "--strip-unneeded", str(artifact)], check=True)
            artifacts.append(audit_artifact(artifact, source, abi))
        manifest = {
            "schema": 1,
            "name": source["name"],
            "kind": source["kind"],
            "ndkVersion": source["ndkVersion"],
            "androidApi": source["androidApi"],
            "artifacts": artifacts,
        }
        (staged / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")
        publish(staged, output)
    return output


def default_ndk(runtime):
    if os.environ.get("ANDROID_NDK_HOME"):
        return os.environ["ANDROID_NDK_HOME"]
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    properties = runtime.parent / "app/android/local.properties"
    if not sdk and properties.is_file():
        for line in properties.read_text(encoding="utf-8").splitlines():
            if line.startswith("sdk.dir="):
                sdk = line[len("sdk.dir="):]
    if not sdk:
        return None
    return str(Path(sdk) / "ndk" / load_source(runtime)["ndkVersion"])


def main():
    parser = argparse.ArgumentParser(description="Build libdshchroot.so (real chroot launcher)")
    parser.add_argument("--ndk", default=default_ndk(RUNTIME),
                        help="NDK 28.2.13676358 (default: ANDROID_NDK_HOME, else the Android SDK's ndk/)")
    parser.add_argument("--abi", default="arm64-v8a", choices=["arm64-v8a", "x86_64", "all"],
                        help="target ABI (default arm64-v8a)")
    args = parser.parse_args()
    if not args.ndk:
        parser.error("no NDK: pass --ndk, or set ANDROID_NDK_HOME or ANDROID_HOME")
    abis = ["arm64-v8a", "x86_64"] if args.abi == "all" else [args.abi]
    try:
        output = build(RUNTIME, args.ndk, abis)
    except (OSError, ValueError, struct.error, subprocess.CalledProcessError) as error:
        print("kernel-chroot build failed: " + str(error), file=sys.stderr)
        return 1
    print("kernel-chroot: " + str(output))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
