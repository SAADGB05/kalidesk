//! PTY-backed proot sessions.
//!
//! Each session owns a pty master fd and the pid of the proot process that was
//! spawned on the pty slave. The child is a session leader, so `kill(-pid)`
//! takes down the whole proot process tree.
//!
//! Everything that happens here (command line, first output bytes, EOF, exit
//! status) is written to the diagnostic log (`diag`) so the app can show it.

use std::collections::HashMap;
use std::ffi::CString;
use std::fs;
use std::os::raw::{c_char, c_int, c_void};
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use crate::diag;

struct Session {
    master: c_int,
    pid: libc::pid_t,
    out_bytes: AtomicUsize,
    logged_bytes: AtomicUsize,
    eof: AtomicBool,
    reaped: AtomicBool,
    exit_code: AtomicI32,
    reap_lock: Mutex<()>,
}

unsafe impl Send for Session {}
unsafe impl Sync for Session {}

static SESSIONS: OnceLock<Mutex<HashMap<i64, Arc<Session>>>> = OnceLock::new();
static NEXT_ID: AtomicI64 = AtomicI64::new(1);

fn sessions() -> &'static Mutex<HashMap<i64, Arc<Session>>> {
    SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn get_session(handle: i64) -> Result<Arc<Session>, String> {
    sessions()
        .lock()
        .map_err(|_| "session table poisoned".to_string())?
        .get(&handle)
        .cloned()
        .ok_or_else(|| format!("unknown session handle {handle}"))
}

extern "C" {
    // Provided by bionic's libc.so (verified on Android 13 arm64).
    fn openpty(
        amaster: *mut c_int,
        aslave: *mut c_int,
        name: *mut c_char,
        termp: *const c_void,
        winp: *const c_void,
    ) -> c_int;
}

fn describe_exit(code: i32) -> String {
    if code >= 128 {
        format!("killed by signal {}", code - 128)
    } else {
        format!("exited normally with code {code}")
    }
}

fn decode_status(status: c_int) -> i32 {
    if libc::WIFEXITED(status) {
        libc::WEXITSTATUS(status)
    } else if libc::WIFSIGNALED(status) {
        128 + libc::WTERMSIG(status)
    } else {
        -2
    }
}

/// Reaps the proot process exactly once. With `block == false` returns `None`
/// if it is still running.
fn reap(s: &Session, block: bool) -> Option<i32> {
    let _g = match s.reap_lock.lock() {
        Ok(g) => g,
        Err(p) => p.into_inner(),
    };
    if s.reaped.load(Ordering::SeqCst) {
        return Some(s.exit_code.load(Ordering::SeqCst));
    }
    let flags = if block { 0 } else { libc::WNOHANG };
    let mut status: c_int = 0;
    loop {
        let r = unsafe { libc::waitpid(s.pid, &mut status, flags) };
        if r < 0 {
            let e = std::io::Error::last_os_error();
            if e.kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            diag::log(format!("waitpid(pid={}) failed: {e}", s.pid));
            return None;
        }
        if r == 0 {
            diag::log(format!("proot pid={} is still running after pty EOF", s.pid));
            return None;
        }
        let code = decode_status(status);
        s.exit_code.store(code, Ordering::SeqCst);
        s.reaped.store(true, Ordering::SeqCst);
        diag::log(format!(
            "proot pid={} ended: raw_status=0x{:x} code={} ({})",
            s.pid,
            status,
            code,
            describe_exit(code)
        ));
        return Some(code);
    }
}

fn on_eof(s: &Session, why: &str) {
    if s.eof.swap(true, Ordering::SeqCst) {
        return;
    }
    diag::log(format!(
        "pty EOF ({why}): total_out={} bytes, waiting for proot pid={}",
        s.out_bytes.load(Ordering::Relaxed),
        s.pid
    ));
    let _ = reap(s, true);
}

pub fn start(rootfs: &str, files_dir: &str, cols: c_int, rows: c_int) -> Result<i64, String> {
    start_impl(rootfs, files_dir, cols, rows, None)
}

/// Starts a non-interactive proot session that runs `script` with `bash -lc`.
/// Used for package installation and for the XFCE/noVNC desktop stack.
pub fn start_command(
    rootfs: &str,
    files_dir: &str,
    cols: c_int,
    rows: c_int,
    script: &str,
) -> Result<i64, String> {
    start_impl(rootfs, files_dir, cols, rows, Some(script))
}

fn start_impl(
    rootfs: &str,
    files_dir: &str,
    cols: c_int,
    rows: c_int,
    script: Option<&str>,
) -> Result<i64, String> {
    let files = Path::new(files_dir);
    let usr = files.join("usr");
    let proot_bin = usr.join("bin/proot");
    let loader = usr.join("libexec/proot/loader");
    let tmp_dir = usr.join("tmp");
    let resolv = files.join("resolv.conf");

    diag::log(format!(
        "session.start: rootfs={rootfs} files={files_dir} size={cols}x{rows}"
    ));

    if !proot_bin.exists() {
        let e = format!(
            "proot is not installed at {} (run install first)",
            proot_bin.display()
        );
        diag::log(format!("session.start FAILED: {e}"));
        return Err(e);
    }
    if !loader.exists() {
        let e = format!("proot loader missing at {}", loader.display());
        diag::log(format!("session.start FAILED: {e}"));
        return Err(e);
    }
    if !Path::new(rootfs).join("bin/bash").exists()
        && !Path::new(rootfs).join("usr/bin/bash").exists()
    {
        let e = format!("rootfs at {rootfs} has no bash");
        diag::log(format!("session.start FAILED: {e}"));
        return Err(e);
    }
    fs::create_dir_all(&tmp_dir).map_err(|e| format!("mkdir tmp: {e}"))?;
    if !resolv.exists() {
        fs::write(&resolv, "nameserver 1.1.1.1\nnameserver 1.0.0.1\n")
            .map_err(|e| format!("write resolv.conf: {e}"))?;
    }

    let mut binds: Vec<String> = vec![
        "/dev".into(),
        "/proc".into(),
        "/sys".into(),
        format!("{}:/tmp", tmp_dir.display()),
        format!("{}:/etc/resolv.conf", resolv.display()),
    ];
    // Xvnc/XFCE may want shared memory; bind it only when the host has it.
    if Path::new("/dev/shm").exists() {
        binds.push("/dev/shm".into());
    }

    let mut args: Vec<String> = vec![
        proot_bin.to_string_lossy().into_owned(),
        "--link2symlink".into(),
        "-0".into(),
        "--kill-on-exit".into(),
        "-r".into(),
        rootfs.to_string(),
    ];
    for b in &binds {
        args.push("-b".into());
        args.push(b.clone());
    }
    args.extend([
        "-w".into(),
        "/root".into(),
        "/usr/bin/env".into(),
        "-i".into(),
        "HOME=/root".into(),
        "TERM=xterm-256color".into(),
        "LANG=C.UTF-8".into(),
        "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin".into(),
        "/bin/bash".into(),
    ]);
    match script {
        Some(s) => {
            args.push("-lc".into());
            args.push(s.to_string());
        }
        None => args.push("-l".into()),
    }

    let envs: Vec<String> = vec![
        format!("PROOT_TMP_DIR={}", tmp_dir.display()),
        format!("PROOT_LOADER={}", loader.display()),
    ];

    diag::log(format!("proot argv: {}", args.join(" ")));
    if let Some(s) = script {
        diag::log(format!("command script:\n{s}"));
    }
    diag::log(format!("proot env: {}", envs.join(" ")));

    let c_args: Vec<CString> = args
        .iter()
        .map(|s| CString::new(s.as_str()).map_err(|_| format!("bad argument: {s}")))
        .collect::<Result<_, _>>()?;
    let c_envs: Vec<CString> = envs
        .iter()
        .map(|s| CString::new(s.as_str()).map_err(|_| format!("bad env: {s}")))
        .collect::<Result<_, _>>()?;

    let mut argv: Vec<*const c_char> = c_args.iter().map(|c| c.as_ptr()).collect();
    argv.push(std::ptr::null());
    let mut envp: Vec<*const c_char> = c_envs.iter().map(|c| c.as_ptr()).collect();
    envp.push(std::ptr::null());

    let mut master: c_int = -1;
    let mut slave: c_int = -1;
    unsafe {
        if openpty(
            &mut master,
            &mut slave,
            std::ptr::null_mut(),
            std::ptr::null(),
            std::ptr::null(),
        ) != 0
        {
            let e = format!("openpty failed: {}", std::io::Error::last_os_error());
            diag::log(format!("session.start FAILED: {e}"));
            return Err(e);
        }
        diag::log(format!("openpty ok: master={master} slave={slave}"));
        let ws = libc::winsize {
            ws_row: rows.max(1).min(u16::MAX as c_int) as u16,
            ws_col: cols.max(1).min(u16::MAX as c_int) as u16,
            ws_xpixel: 0,
            ws_ypixel: 0,
        };
        libc::ioctl(master, libc::TIOCSWINSZ as _, &ws);
        libc::fcntl(master, libc::F_SETFD, libc::FD_CLOEXEC);
    }

    let pid = unsafe { libc::fork() };
    if pid < 0 {
        let err = std::io::Error::last_os_error();
        unsafe {
            libc::close(master);
            libc::close(slave);
        }
        let e = format!("fork failed: {err}");
        diag::log(format!("session.start FAILED: {e}"));
        return Err(e);
    }

    if pid == 0 {
        // Child: only async-signal-safe calls until execve.
        unsafe {
            libc::close(master);
            libc::setsid();
            libc::ioctl(slave, libc::TIOCSCTTY as _, 0);
            libc::dup2(slave, 0);
            libc::dup2(slave, 1);
            libc::dup2(slave, 2);
            if slave > 2 {
                libc::close(slave);
            }
            libc::execve(c_args[0].as_ptr(), argv.as_ptr(), envp.as_ptr());
            libc::_exit(127);
        }
    }

    unsafe {
        libc::close(slave);
    }

    diag::log(format!("fork ok: proot pid={pid}"));

    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    sessions()
        .lock()
        .map_err(|_| "session table poisoned".to_string())?
        .insert(
            id,
            Arc::new(Session {
                master,
                pid,
                out_bytes: AtomicUsize::new(0),
                logged_bytes: AtomicUsize::new(0),
                eof: AtomicBool::new(false),
                reaped: AtomicBool::new(false),
                exit_code: AtomicI32::new(-1),
                reap_lock: Mutex::new(()),
            }),
        );
    diag::log(format!("session handle={id} created"));
    Ok(id)
}

pub fn read(handle: i64, buf: &mut [i8]) -> Result<usize, String> {
    let s = get_session(handle)?;
    loop {
        let n = unsafe { libc::read(s.master, buf.as_mut_ptr() as *mut c_void, buf.len()) };
        if n < 0 {
            let e = std::io::Error::last_os_error();
            if e.kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            // EIO means the slave side was closed: treat as EOF.
            if e.raw_os_error() == Some(libc::EIO) {
                on_eof(&s, "EIO");
                return Ok(0);
            }
            diag::log(format!("pty read error: {e}"));
            return Err(format!("pty read: {e}"));
        }
        if n == 0 {
            on_eof(&s, "read=0");
            return Ok(0);
        }
        let n = n as usize;
        let prev = s.out_bytes.fetch_add(n, Ordering::Relaxed);
        if prev == 0 {
            diag::log(format!("pty first output: {n} bytes"));
        }
        let logged = s.logged_bytes.fetch_add(n, Ordering::Relaxed);
        if logged < 2048 {
            let take = n.min(2048 - logged);
            let bytes = unsafe { std::slice::from_raw_parts(buf.as_ptr() as *const u8, take) };
            diag::log(format!(
                "pty out[+{logged}]: {}",
                diag::escape_bytes(bytes)
            ));
        }
        return Ok(n);
    }
}

pub fn write(handle: i64, data: &[u8]) -> Result<usize, String> {
    let s = get_session(handle)?;
    let mut off = 0usize;
    while off < data.len() {
        let n = unsafe {
            libc::write(
                s.master,
                data[off..].as_ptr() as *const c_void,
                data.len() - off,
            )
        };
        if n < 0 {
            let e = std::io::Error::last_os_error();
            if e.kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            if e.raw_os_error() == Some(libc::EIO) || e.raw_os_error() == Some(libc::EPIPE) {
                diag::log(format!("pty write: slave closed ({e})"));
                return Ok(off);
            }
            diag::log(format!("pty write error: {e}"));
            return Err(format!("pty write: {e}"));
        }
        off += n as usize;
    }
    Ok(off)
}

pub fn resize(handle: i64, cols: c_int, rows: c_int) -> Result<(), String> {
    let s = get_session(handle)?;
    let ws = libc::winsize {
        ws_row: rows.max(1).min(u16::MAX as c_int) as u16,
        ws_col: cols.max(1).min(u16::MAX as c_int) as u16,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    let r = unsafe { libc::ioctl(s.master, libc::TIOCSWINSZ as _, &ws) };
    if r != 0 {
        let e = format!("TIOCSWINSZ failed: {}", std::io::Error::last_os_error());
        diag::log(format!("resize: {e}"));
        return Err(e);
    }
    diag::log(format!("resize {cols}x{rows}"));
    Ok(())
}

/// Exit status of the proot process: 0..255 for a normal exit, 128+signal when
/// killed by a signal, -1 while still running, -2 unknown.
pub fn exit_info(handle: i64) -> Result<i32, String> {
    let s = get_session(handle)?;
    Ok(s.exit_code.load(Ordering::SeqCst))
}

pub fn stop(handle: i64) -> Result<(), String> {
    let removed = sessions()
        .lock()
        .map_err(|_| "session table poisoned".to_string())?
        .remove(&handle);
    let s = removed.ok_or_else(|| format!("unknown session handle {handle}"))?;
    unsafe {
        // The child is a session leader; negative pid targets its process group.
        libc::kill(-s.pid, libc::SIGKILL);
        libc::kill(s.pid, libc::SIGKILL);
    }
    if !s.reaped.load(Ordering::SeqCst) {
        let _ = reap(&s, true);
    }
    let code = s.exit_code.load(Ordering::SeqCst);
    unsafe {
        libc::close(s.master);
    }
    diag::log(format!(
        "session.stop: handle={handle} pid={} exit={code}",
        s.pid
    ));
    Ok(())
}
