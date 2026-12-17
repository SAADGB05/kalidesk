//! Copies the bundled proot + its shared libraries from the APK's native
//! library directory into a private, executable directory layout:
//!
//! ```text
//! <filesDir>/usr/bin/proot
//! <filesDir>/usr/lib/libtalloc.so.2
//! <filesDir>/usr/lib/libandroid-shmem.so
//! <filesDir>/usr/libexec/proot/loader
//! <filesDir>/usr/tmp/
//! <filesDir>/resolv.conf
//! ```
//!
//! `libproot.so` is patched at build time (patchelf) to have
//! `RUNPATH=$ORIGIN/../lib`, so it needs no `LD_LIBRARY_PATH` at runtime, and
//! the guest never sees host libraries.

use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;

fn copy_executable(src: &Path, dst: &Path, mode: u32) -> Result<(), String> {
    if !src.exists() {
        return Err(format!(
            "bundled binary missing: {} (did the CI fetch proot?)",
            src.display()
        ));
    }
    let tmp = dst.with_extension("tmp");
    fs::copy(src, &tmp).map_err(|e| format!("copy {}: {e}", src.display()))?;
    fs::set_permissions(&tmp, fs::Permissions::from_mode(mode))
        .map_err(|e| format!("chmod {}: {e}", tmp.display()))?;
    fs::rename(&tmp, dst).map_err(|e| format!("rename {}: {e}", dst.display()))?;
    Ok(())
}

pub fn install(native_lib_dir: &Path, files_dir: &Path) -> Result<(), String> {
    let usr = files_dir.join("usr");
    for dir in ["bin", "lib", "libexec/proot", "tmp"] {
        fs::create_dir_all(usr.join(dir)).map_err(|e| format!("mkdir {dir}: {e}"))?;
    }

    copy_executable(
        &native_lib_dir.join("libproot.so"),
        &usr.join("bin/proot"),
        0o700,
    )?;
    copy_executable(
        &native_lib_dir.join("libproot_libtalloc.so"),
        &usr.join("lib/libtalloc.so.2"),
        0o700,
    )?;
    copy_executable(
        &native_lib_dir.join("libproot_libandroid_shmem.so"),
        &usr.join("lib/libandroid-shmem.so"),
        0o700,
    )?;
    copy_executable(
        &native_lib_dir.join("libproot_loader.so"),
        &usr.join("libexec/proot/loader"),
        0o700,
    )?;

    // DNS for the guest (Android has no /etc/resolv.conf for apps).
    fs::write(
        files_dir.join("resolv.conf"),
        "nameserver 1.1.1.1\nnameserver 1.0.0.1\n",
    )
    .map_err(|e| format!("write resolv.conf: {e}"))?;

    Ok(())
}
