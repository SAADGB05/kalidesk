//! Streaming `.tar.xz` extraction into a rootfs directory.
//!
//! * Reports progress as *compressed* bytes consumed / total compressed size.
//! * Strips a single top-level directory if the archive has one (Kali's
//!   NetHunter rootfs tarballs wrap everything in `kali-arm64/`).
//! * Extracts regular files, directories and symlinks.
//! * Hard links are recreated as *relative symlinks*: Android app storage
//!   refuses `link(2)` with EACCES on many devices. This is the same trick
//!   `proot --link2symlink` uses.
//! * Device nodes / FIFOs are skipped (they cannot be created without root
//!   and proot binds the host `/dev` over the guest one anyway).
//! * All paths are validated by hand: no `..`, no absolute paths, and no
//!   writing through a previously extracted symlink.

use std::ffi::OsString;
use std::fs::{self, File};
use std::io::{self, Read};
use std::os::unix::fs::{symlink, PermissionsExt};
use std::path::{Component, Path, PathBuf};

use xz2::read::XzDecoder;

const REPORT_STEP: u64 = 256 * 1024;

struct CountingReader<'a, R, F: Fn(u64, u64)> {
    inner: R,
    done: u64,
    total: u64,
    last_report: u64,
    cb: &'a F,
}

impl<'a, R: Read, F: Fn(u64, u64)> Read for CountingReader<'a, R, F> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.done += n as u64;
        if self.done - self.last_report >= REPORT_STEP || n == 0 {
            self.last_report = self.done;
            let done = self.done.min(self.total);
            (self.cb)(done, self.total);
        }
        Ok(n)
    }
}

struct Stats {
    unpacked: u64,
    symlinked_hardlinks: u64,
    skipped: u64,
    failed: u64,
    first_errors: Vec<String>,
}

impl Stats {
    fn note_error(&mut self, path: &str, msg: String) {
        self.failed += 1;
        if self.first_errors.len() < 15 {
            self.first_errors.push(format!("{path}: {msg}"));
        }
    }
}

/// Normalizes an archive path to safe relative components.
fn safe_components(path: &Path) -> Result<Vec<OsString>, String> {
    let mut out = Vec::new();
    for c in path.components() {
        match c {
            Component::Normal(s) => out.push(s.to_os_string()),
            Component::CurDir => {}
            Component::ParentDir => return Err("contains '..'".into()),
            Component::RootDir | Component::Prefix(_) => return Err("absolute path".into()),
        }
    }
    Ok(out)
}

/// Rejects writing through a symlink that is already on disk.
fn ensure_safe_parents(dest: &Path, rel: &Path) -> Result<(), String> {
    let mut cur = dest.to_path_buf();
    let mut comps = rel.components().peekable();
    while let Some(c) = comps.next() {
        if comps.peek().is_none() {
            break;
        }
        cur.push(c.as_os_str());
        match fs::symlink_metadata(&cur) {
            Ok(md) if md.file_type().is_symlink() => {
                return Err(format!("parent {} is a symlink", cur.display()));
            }
            Ok(md) if !md.is_dir() => {
                return Err(format!("parent {} is not a directory", cur.display()));
            }
            _ => {}
        }
    }
    Ok(())
}

fn remove_existing(path: &Path) -> io::Result<()> {
    match fs::symlink_metadata(path) {
        Ok(md) if md.is_dir() => fs::remove_dir_all(path),
        Ok(_) => fs::remove_file(path),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
    }
}

/// Relative path from directory `from_dir` to `to` (both relative to the
/// same base).
fn relative_between(from_dir: &Path, to: &Path) -> PathBuf {
    let f: Vec<_> = from_dir.components().collect();
    let t: Vec<_> = to.components().collect();
    let mut i = 0;
    while i < f.len() && i < t.len() && f[i] == t[i] {
        i += 1;
    }
    let mut out = PathBuf::new();
    for _ in i..f.len() {
        out.push("..");
    }
    for c in &t[i..] {
        out.push(c.as_os_str());
    }
    if out.as_os_str().is_empty() {
        out.push(".");
    }
    out
}

/// Strips `prefix` (a single leading directory name) from `comps`.
fn strip_prefix(comps: &[OsString], prefix: &Option<OsString>) -> Option<Vec<OsString>> {
    match prefix {
        None => Some(comps.to_vec()),
        Some(p) => {
            if comps.first() == Some(p) {
                Some(comps[1..].to_vec())
            } else {
                None
            }
        }
    }
}

fn comps_to_path(comps: &[OsString]) -> PathBuf {
    let mut p = PathBuf::new();
    for c in comps {
        p.push(c);
    }
    p
}

pub fn extract_xz_tar<F: Fn(u64, u64)>(
    archive_path: &Path,
    dest: &Path,
    progress: &F,
) -> Result<(), String> {
    let file = File::open(archive_path)
        .map_err(|e| format!("open archive {}: {e}", archive_path.display()))?;
    let total = file
        .metadata()
        .map_err(|e| format!("stat archive: {e}"))?
        .len();
    if total == 0 {
        return Err("archive is empty".into());
    }

    fs::create_dir_all(dest).map_err(|e| format!("mkdir {}: {e}", dest.display()))?;

    let reader = CountingReader {
        inner: file,
        done: 0,
        total,
        last_report: 0,
        cb: progress,
    };
    let decoder = XzDecoder::new_multi_decoder(reader);
    let mut archive = tar::Archive::new(decoder);
    archive.set_preserve_permissions(true);
    archive.set_preserve_mtime(true);
    archive.set_unpack_xattrs(false);
    // Note: device nodes are skipped by us; tar's own unpack handlers are only
    // used for regular files, which never need mknod.
    archive.set_ignore_zeros(false);

    let entries = archive
        .entries()
        .map_err(|e| format!("cannot read tar stream (corrupt archive or not an xz tar?): {e}"))?;

    let mut stats = Stats {
        unpacked: 0,
        symlinked_hardlinks: 0,
        skipped: 0,
        failed: 0,
        first_errors: Vec::new(),
    };
    let mut seen_first = false;
    let mut prefix: Option<OsString> = None;

    for item in entries {
        let mut entry = match item {
            Ok(e) => e,
            Err(e) => return Err(format!("corrupt tar entry: {e}")),
        };
        let raw_path = match entry.path() {
            Ok(p) => p.into_owned(),
            Err(e) => {
                stats.note_error("<bad path>", e.to_string());
                continue;
            }
        };
        let comps = match safe_components(&raw_path) {
            Ok(c) => c,
            Err(e) => {
                stats.note_error(&raw_path.display().to_string(), e);
                continue;
            }
        };
        let kind = entry.header().entry_type();

        if !seen_first {
            seen_first = true;
            // A single leading directory that wraps everything (e.g. kali-arm64/).
            if kind.is_dir() && comps.len() == 1 {
                prefix = Some(comps[0].clone());
            }
        }

        let rel_comps = match strip_prefix(&comps, &prefix) {
            Some(c) => c,
            None => {
                stats.skipped += 1;
                if stats.first_errors.len() < 15 {
                    stats
                        .first_errors
                        .push(format!("{}: outside top-level dir", raw_path.display()));
                }
                continue;
            }
        };
        if rel_comps.is_empty() {
            // The top-level directory itself; `dest` already exists.
            stats.skipped += 1;
            continue;
        }
        let rel = comps_to_path(&rel_comps);
        let dst = dest.join(&rel);
        let disp = rel.display().to_string();

        let res: Result<bool, String> = (|| {
            if kind.is_dir() {
                if let Err(e) = ensure_safe_parents(dest, &rel) {
                    return Err(e);
                }
                match fs::symlink_metadata(&dst) {
                    Ok(md) if md.is_dir() => {}
                    Ok(_) => {
                        // A file/symlink squatted on a directory path: replace it.
                        remove_existing(&dst).map_err(|e| format!("replace dir: {e}"))?;
                        fs::create_dir_all(&dst).map_err(|e| format!("mkdir: {e}"))?;
                    }
                    Err(_) => fs::create_dir_all(&dst).map_err(|e| format!("mkdir: {e}"))?,
                }
                if let Ok(mode) = entry.header().mode() {
                    let _ = fs::set_permissions(&dst, fs::Permissions::from_mode(mode & 0o7777));
                }
                return Ok(true);
            }
            if kind.is_symlink() {
                ensure_safe_parents(dest, &rel)?;
                let target = entry
                    .link_name()
                    .map_err(|e| format!("link name: {e}"))?
                    .ok_or_else(|| "symlink without target".to_string())?;
                if let Some(parent) = dst.parent() {
                    fs::create_dir_all(parent).map_err(|e| format!("mkdir parent: {e}"))?;
                }
                remove_existing(&dst).map_err(|e| format!("remove: {e}"))?;
                symlink(&target, &dst).map_err(|e| format!("symlink -> {}: {e}", target.display()))?;
                return Ok(true);
            }
            if kind.is_hard_link() {
                ensure_safe_parents(dest, &rel)?;
                let target_raw = entry
                    .link_name()
                    .map_err(|e| format!("link name: {e}"))?
                    .ok_or_else(|| "hard link without target".to_string())?;
                let target_comps = safe_components(&target_raw)?;
                let target_rel_comps = strip_prefix(&target_comps, &prefix)
                    .ok_or_else(|| format!("hard link target {} is outside root", target_raw.display()))?;
                let target_rel = comps_to_path(&target_rel_comps);
                let from_dir = rel.parent().unwrap_or_else(|| Path::new(""));
                let link_target = relative_between(from_dir, &target_rel);
                if let Some(parent) = dst.parent() {
                    fs::create_dir_all(parent).map_err(|e| format!("mkdir parent: {e}"))?;
                }
                remove_existing(&dst).map_err(|e| format!("remove: {e}"))?;
                symlink(&link_target, &dst)
                    .map_err(|e| format!("symlink -> {}: {e}", link_target.display()))?;
                return Ok(true);
            }
            if kind.is_file() {
                ensure_safe_parents(dest, &rel)?;
                if let Some(parent) = dst.parent() {
                    fs::create_dir_all(parent).map_err(|e| format!("mkdir parent: {e}"))?;
                }
                remove_existing(&dst).map_err(|e| format!("remove: {e}"))?;
                entry.set_preserve_permissions(true);
                entry.set_preserve_mtime(true);
                entry.unpack(&dst).map_err(|e| format!("unpack: {e}"))?;
                return Ok(true);
            }
            Ok(false)
        })();

        match res {
            Ok(true) => {
                stats.unpacked += 1;
                if kind.is_hard_link() {
                    stats.symlinked_hardlinks += 1;
                }
            }
            Ok(false) => stats.skipped += 1,
            Err(e) => stats.note_error(&disp, e),
        }
    }

    progress(total, total);

    let os_release = dest.join("etc").join("os-release");
    if !os_release.exists() {
        return Err(format!(
            "extraction finished but etc/os-release is missing (extracted {}, failed {}, skipped {}). Not an arm64 Linux rootfs? Errors: {}",
            stats.unpacked,
            stats.failed,
            stats.skipped,
            stats.first_errors.join("; ")
        ));
    }

    Ok(())
}
