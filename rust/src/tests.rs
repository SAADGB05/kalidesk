//! On-device verification tests (run with `cargo test` on an Android host or
//! with the crate cross-compiled). Gated by environment variables so a plain
//! `cargo test` is a no-op.
//!
//! 1. `KALIDESK_TEST_ARCHIVE` + `KALIDESK_TEST_DEST`
//!      extracts a real rootfs tarball and checks `etc/os-release`.
//! 2. `KALIDESK_TEST_FILES_DIR` + `KALIDESK_TEST_ROOTFS` + `KALIDESK_TEST_NATIVE_LIB_DIR`
//!      installs proot, opens a real PTY session, runs a command and checks output.

use std::path::Path;

#[test]
fn extract_real_archive() {
    let archive = match std::env::var("KALIDESK_TEST_ARCHIVE") {
        Ok(v) => v,
        Err(_) => {
            eprintln!("skipped: KALIDESK_TEST_ARCHIVE not set");
            return;
        }
    };
    let dest = std::env::var("KALIDESK_TEST_DEST").expect("KALIDESK_TEST_DEST required");
    let _ = std::fs::remove_dir_all(&dest);
    let last = std::cell::Cell::new(0u64);
    let progress = |done: u64, total: u64| {
        if done - last.get() >= 8 * 1024 * 1024 || done == total {
            last.set(done);
            eprintln!("progress: {done}/{total}");
        }
    };
    crate::extract::extract_xz_tar(Path::new(&archive), Path::new(&dest), &progress)
        .expect("extract failed");
    assert!(Path::new(&dest).join("etc/os-release").exists());
    assert!(Path::new(&dest).join("bin/bash").exists());
}

#[test]
fn proot_session_smoke() {
    let files_dir = match std::env::var("KALIDESK_TEST_FILES_DIR") {
        Ok(v) => v,
        Err(_) => {
            eprintln!("skipped: KALIDESK_TEST_FILES_DIR not set");
            return;
        }
    };
    let rootfs = std::env::var("KALIDESK_TEST_ROOTFS").expect("KALIDESK_TEST_ROOTFS required");
    let lib_dir =
        std::env::var("KALIDESK_TEST_NATIVE_LIB_DIR").expect("KALIDESK_TEST_NATIVE_LIB_DIR required");

    crate::proot::install(Path::new(&lib_dir), Path::new(&files_dir)).expect("install proot");

    let handle = crate::session::start(&rootfs, &files_dir, 100, 30).expect("start session");

    // Wait for the shell prompt, then send a command.
    let mut output: Vec<u8> = Vec::new();
    let mut buf = [0i8; 4096];
    let mut sent = false;
    loop {
        let n = crate::session::read(handle, &mut buf).expect("pty read");
        if n == 0 {
            break;
        }
        let bytes = unsafe { std::slice::from_raw_parts(buf.as_ptr() as *const u8, n) };
        output.extend_from_slice(bytes);
        // The Kali prompt contains ANSI color codes right after '#', so wait
        // for the first '#'. Input sent early is queued by the pty anyway.
        if !sent && output.contains(&b'#') {
            sent = true;
            std::thread::sleep(std::time::Duration::from_millis(200));
            let cmd = b"echo RUST_PTY_OK; id -u; tty; exit\n";
            crate::session::write(handle, cmd).expect("pty write");
        }
    }
    crate::session::stop(handle).expect("stop");
    let text = String::from_utf8_lossy(&output);
    assert!(text.contains("RUST_PTY_OK"), "output was: {text:?}");
    assert!(text.contains("/dev/pts/"), "no tty in output: {text:?}");
}
