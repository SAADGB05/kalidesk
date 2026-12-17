//! PTY-backed proot sessions.
//!
//! Each session owns a pty master fd and the pid of the proot process that was
//! spawned on the pty slave. The child is a session leader, so `kill(-pid)`
//! takes down the whole proot process tree.

use std::collections::HashMap;
use std::ffi::CString;
use std::fs;
use std::os::raw::{c_char, c_int, c_void};
use std::path::Path;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

struct Session {
    master: c_int,
    pid: libc::pid_t,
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

pub fn start(rootfs: &str, files_dir: &str, cols: c_int, rows: c_int) -> Result<i64, String> {
    let files = Path::new(files_dir);
    let usr = files.join("usr");
    let proot_bin = usr.join("bin/proot");
    let loader = usr.join("libexec/proot/loader");
    let tmp_dir = usr.join("tmp");
    let resolv = files.join("resolv.conf");

    if !proot_bin.exists() {
        return Err(format!(
            "proot is not installed at {} (run install first)",
            proot_bin.display()
        ));
    }
    if !loader.exists() {
        return Err(format!("proot loader missing at {}", loader.display()));
    }
    if !Path::new(rootfs).join("bin/bash").exists()
        && !Path::new(rootfs).join("usr/bin/bash").exists()
    {
        return Err(format!("rootfs at {rootfs} has no bash"));
    }
    fs::create_dir_all(&tmp_dir).map_err(|e| format!("mkdir tmp: {e}"))?;
    if !resolv.exists() {
        fs::write(&resolv, "nameserver 1.1.1.1\nnameserver 1.0.0.1\n")
            .map_err(|e| format!("write resolv.conf: {e}"))?;
    }

    let args: Vec<String> = vec![
        proot_bin.to_string_lossy().into_owned(),
        "--link2symlink".into(),
        "-0".into(),
        "--kill-on-exit".into(),
        "-r".into(),
        rootfs.to_string(),
        "-b".into(),
        "/dev".into(),
        "-b".into(),
        "/proc".into(),
        "-b".into(),
        "/sys".into(),
        "-b".into(),
        format!("{}:/tmp", tmp_dir.display()),
        "-b".into(),
        format!("{}:/etc/resolv.conf", resolv.display()),
        "-w".into(),
        "/root".into(),
        "/usr/bin/env".into(),
        "-i".into(),
        "HOME=/root".into(),
        "TERM=xterm-256color".into(),
        "LANG=C.UTF-8".into(),
        "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin".into(),
        "/bin/bash".into(),
        "-l".into(),
    ];

    let envs: Vec<String> = vec![
        format!("PROOT_TMP_DIR={}", tmp_dir.display()),
        format!("PROOT_LOADER={}", loader.display()),
    ];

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
            return Err(format!(
                "openpty failed: {}",
                std::io::Error::last_os_error()
            ));
        }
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
        return Err(format!("fork failed: {err}"));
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

    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    sessions()
        .lock()
        .map_err(|_| "session table poisoned".to_string())?
        .insert(id, Arc::new(Session { master, pid }));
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
                return Ok(0);
            }
            return Err(format!("pty read: {e}"));
        }
        return Ok(n as usize);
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
                return Ok(off);
            }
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
        return Err(format!(
            "TIOCSWINSZ failed: {}",
            std::io::Error::last_os_error()
        ));
    }
    Ok(())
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
        let mut status: c_int = 0;
        loop {
            let r = libc::waitpid(s.pid, &mut status, 0);
            if r < 0 && std::io::Error::last_os_error().kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            break;
        }
        libc::close(s.master);
    }
    Ok(())
}
