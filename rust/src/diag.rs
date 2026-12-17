//! Tiny in-memory diagnostic log drained by Kotlin (the in-app "Diagnostics log"
//! panel) through `nativeDrainLog`. Only touches a mutex around a VecDeque and
//! is never called from the forked child before `execve`.

use std::collections::VecDeque;
use std::sync::{Mutex, OnceLock};
use std::time::Instant;

const MAX_LINES: usize = 500;

static LOG: OnceLock<Mutex<VecDeque<String>>> = OnceLock::new();
static T0: OnceLock<Instant> = OnceLock::new();

fn buf() -> &'static Mutex<VecDeque<String>> {
    LOG.get_or_init(|| Mutex::new(VecDeque::new()))
}

pub fn log(msg: impl AsRef<str>) {
    let t0 = T0.get_or_init(Instant::now);
    let ms = t0.elapsed().as_millis();
    let line = format!("[+{}.{:03}s] {}", ms / 1000, ms % 1000, msg.as_ref());
    if let Ok(mut g) = buf().lock() {
        if g.len() >= MAX_LINES {
            g.pop_front();
        }
        g.push_back(line);
    }
}

pub fn drain() -> String {
    match buf().lock() {
        Ok(mut g) => {
            let v: Vec<String> = g.drain(..).collect();
            v.join("\n")
        }
        Err(_) => "[diag] log mutex poisoned".to_string(),
    }
}

/// Printable, escaped preview of raw terminal bytes for the log.
pub fn escape_bytes(bytes: &[u8]) -> String {
    let mut out = String::new();
    for &b in bytes {
        match b {
            b'\n' => out.push_str("\\n"),
            b'\r' => out.push_str("\\r"),
            b'\t' => out.push_str("\\t"),
            0x1b => out.push_str("\\e"),
            0x20..=0x7e => out.push(b as char),
            _ => out.push_str(&format!("\\x{b:02x}")),
        }
    }
    out
}
