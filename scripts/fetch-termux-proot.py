#!/usr/bin/env python3
"""Fetch Termux's proot + runtime libraries and place them into jniLibs.

Package filenames are resolved from the Termux repository index at run time,
so version bumps in the repo do not break the build.

Outputs (arm64-v8a):
  app/src/main/jniLibs/arm64-v8a/libproot.so
  app/src/main/jniLibs/arm64-v8a/libproot_loader.so
  app/src/main/jniLibs/arm64-v8a/libproot_libtalloc.so
  app/src/main/jniLibs/arm64-v8a/libproot_libandroid_shmem.so
"""
import os
import shutil
import subprocess
import sys
import tempfile
import urllib.request

MIRROR = os.environ.get("TERMUX_MIRROR", "https://packages.termux.dev/apt/termux-main")
ARCH = "aarch64"
ROOT_PKG = "proot"
# Package name -> (path inside extracted deb, output file name)
BINARIES = {
    "proot": [
        ("usr/bin/proot", "libproot.so"),
        ("usr/libexec/proot/loader", "libproot_loader.so"),
    ],
    "libtalloc": [("usr/lib/libtalloc.so.2", "libproot_libtalloc.so")],
    "libandroid-shmem": [("usr/lib/libandroid-shmem.so", "libproot_libandroid_shmem.so")],
}

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JNI_DIR = os.path.join(REPO_ROOT, "app", "src", "main", "jniLibs", "arm64-v8a")


def http_get(url: str) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": "kalidesk-build"})
    with urllib.request.urlopen(req, timeout=60) as r:
        return r.read()


def parse_packages(text: str) -> dict:
    result = {}
    for stanza in text.split("\n\n"):
        fields = {}
        for line in stanza.splitlines():
            if ": " in line and not line.startswith(" "):
                k, v = line.split(": ", 1)
                fields[k] = v.strip()
        if "Package" in fields:
            result[fields["Package"]] = fields
    return result


def resolve(pkgs: dict, root: str) -> list:
    order, seen, queue = [], set(), [root]
    while queue:
        name = queue.pop(0)
        if name in seen:
            continue
        seen.add(name)
        if name not in pkgs:
            sys.exit(f"package {name!r} not found in Termux index")
        order.append(name)
        deps = pkgs[name].get("Depends", "")
        for dep in deps.split(","):
            dep = dep.strip()
            if not dep:
                continue
            dep = dep.split("(")[0].strip()
            if dep and dep not in seen:
                queue.append(dep)
    return order


def main() -> None:
    index = http_get(f"{MIRROR}/dists/stable/main/binary-{ARCH}/Packages").decode("utf-8", "replace")
    pkgs = parse_packages(index)
    names = resolve(pkgs, ROOT_PKG)
    print("Resolved Termux packages:", ", ".join(names))

    os.makedirs(JNI_DIR, exist_ok=True)
    with tempfile.TemporaryDirectory() as work:
        for name in names:
            if name not in BINARIES:
                # Dependencies we do not need to ship (proot only needs
                # libtalloc + libandroid-shmem, verified with readelf -d).
                print(f"  skipping {name} (not in BINARIES)")
                continue
            filename = pkgs[name]["Filename"]
            url = f"{MIRROR}/{filename}"
            print(f"  downloading {url}")
            deb = os.path.join(work, f"{name}.deb")
            with open(deb, "wb") as f:
                f.write(http_get(url))
            xdir = os.path.join(work, name)
            subprocess.run(["dpkg-deb", "-x", deb, xdir], check=True)
            for rel, out_name in BINARIES[name]:
                src = os.path.join(xdir, "data/data/com.termux/files", rel)
                if not os.path.exists(src):
                    sys.exit(f"missing {rel} inside {name} deb")
                dst = os.path.join(JNI_DIR, out_name)
                shutil.copyfile(src, dst)
                os.chmod(dst, 0o755)
                print(f"  -> {out_name} ({os.path.getsize(dst)} bytes)")

    proot_so = os.path.join(JNI_DIR, "libproot.so")
    # Rewrite RUNPATH (/data/data/com.termux/files/usr/lib) so proot finds
    # its libraries relative to <filesDir>/usr/bin at runtime, with no
    # LD_LIBRARY_PATH leaking into the guest.
    if shutil.which("patchelf"):
        subprocess.run(["patchelf", "--set-rpath", "$ORIGIN/../lib", proot_so], check=True)
        out = subprocess.run(
            ["patchelf", "--print-rpath", proot_so], check=True, capture_output=True, text=True
        ).stdout.strip()
        print("patched RUNPATH:", out)
        if out != "$ORIGIN/../lib":
            sys.exit("patchelf did not apply RUNPATH")
    else:
        sys.exit("patchelf is required (apt-get install patchelf)")


if __name__ == "__main__":
    main()
