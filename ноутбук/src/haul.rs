//! Перенос и копирование. На одном диске это мгновенно; между дисками — копия, проверка и лишь затем удаление.
use crate::shelf::{Fail, Res, place};
use rustix::{fd::OwnedFd, fs::{self as rfs, AtFlags, RenameFlags}, io::Errno};
use std::{ffi::OsStr, fs, os::unix::fs::{MetadataExt, PermissionsExt, symlink}, path::{Path, PathBuf}, sync::atomic::{AtomicU64, Ordering::Relaxed}};

#[derive(Default)]
pub struct Progress { pub done: AtomicU64, pub total: AtomicU64 }

/// Что именно скопировано: по этому списку исходник сверяется перед удалением.
struct Copied { path: PathBuf, dir: bool, version: String }

pub fn weigh(p: &Path) -> std::io::Result<u64> {
    let m = fs::symlink_metadata(p)?;
    if !m.is_dir() { return Ok(if m.is_file() { m.len() } else { 0 }) }
    fs::read_dir(p)?.try_fold(0, |s, e| Ok(s + weigh(&e?.path())?))
}


fn copy_tree(from: &Path, to: &Path, go: &Progress, log: &mut Vec<Copied>) -> Res<()> {
    let m = fs::symlink_metadata(from)?;
    if m.is_symlink() { symlink(fs::read_link(from)?, to)?; }
    else if m.is_dir() {
        fs::create_dir(to)?;
        for e in fs::read_dir(from)? { let e = e?; copy_tree(&e.path(), &to.join(e.file_name()), go, log)? }
        fs::set_permissions(to, fs::Permissions::from_mode(m.mode() & 0o7777))?;
        fs::File::open(to)?.set_modified(m.modified()?)?;
    } else if m.is_file() {
        let (src, dst) = (fs::File::open(from)?, fs::OpenOptions::new().write(true).create_new(true).open(to)?);
        // На btrfs копия может разделить с исходником те же блоки: тогда она готова сразу и места не занимает.
        if rfs::ioctl_ficlone(&dst, &src).is_ok() { go.done.fetch_add(m.len(), Relaxed); }
        else {
            let mut left = m.len();
            loop {
                match rfs::copy_file_range(&src, None, &dst, None, (16 << 20).min(left.max(1)) as usize) {
                    Ok(0) => break,
                    Ok(n) => { left = left.saturating_sub(n as u64); go.done.fetch_add(n as u64, Relaxed); }
                    Err(Errno::XDEV | Errno::INVAL | Errno::OPNOTSUPP | Errno::NOSYS) => {
                        let n = std::io::copy(&mut &src, &mut &dst)?;
                        go.done.fetch_add(n, Relaxed);
                        break;
                    }
                    Err(e) => return Err(e.into()),
                }
            }
            if dst.metadata()?.len() != m.len() { return Err(Fail::Io("файл менялся во время копирования".into())) }
        }
        dst.set_permissions(fs::Permissions::from_mode(m.mode() & 0o7777))?;
        dst.set_modified(m.modified()?)?;
    } else { return Err(Fail::Io("внутри есть особый файл, его не скопировать".into())) }
    log.push(Copied { path: from.into(), dir: m.is_dir(), version: crate::catalog::version(&m) });
    Ok(())
}

pub fn wipe(p: &Path) {
    let _ = if fs::symlink_metadata(p).is_ok_and(|m| m.is_dir()) { fs::remove_dir_all(p) } else { fs::remove_file(p) };
}

/// Копия под скрытым именем, запись на диск и только потом настоящее имя.
fn copy_in(from: &Path, to: &OwnedFd, name: &str, exact: bool, go: &Progress) -> Res<(String, Vec<Copied>)> {
    let total = weigh(from)?;
    go.total.store(total, Relaxed);
    let v = rfs::fstatvfs(to)?;
    if total > v.f_bavail * v.f_frsize { return Err(Fail::Full) }
    let tmp = format!(".polka-{:016x}", crate::api::rand());
    let there = crate::shelf::fd_path(to).join(&tmp);
    let mut log = Vec::new();
    let r = copy_tree(from, &there, go, &mut log).and_then(|()| {
        rfs::syncfs(to)?;
        if exact {
            rfs::renameat_with(to, &tmp, to, name, RenameFlags::NOREPLACE)?;
            Ok(name.to_owned())
        } else { place(to, &tmp, to, name) }
    });
    if r.is_err() { wipe(&there) }
    r.map(|n| (n, log))
}

pub fn copy(dir: &OwnedFd, old: &str, to: &OwnedFd, go: &Progress) -> Res<String> {
    let from = crate::shelf::fd_path(dir).join(old);
    inside(&from, to)?;
    copy_in(&from, to, old, false, go).map(|x| x.0)
}

/// Папку нельзя копировать в неё саму: копия росла бы бесконечно.
fn inside(from: &Path, to: &OwnedFd) -> Res<()> {
    let (Ok(a), Ok(b)) = (fs::canonicalize(from), fs::read_link(crate::shelf::fd_path(to))) else { return Ok(()) };
    if fs::symlink_metadata(from).is_ok_and(|m| m.is_dir()) && b.starts_with(a) { Err(Fail::IntoItself) } else { Ok(()) }
}

/// `exact` — занять ровно это имя или отказать (корзине нужно имя, под которым уже есть запись).
pub fn shift(dir: &OwnedFd, old: &str, to: &OwnedFd, name: &str, exact: bool, go: &Progress) -> Res<String> {
    let quick = if exact { rfs::renameat_with(dir, old, to, name, RenameFlags::NOREPLACE).map(|()| name.to_owned()).map_err(Fail::from) } else { place(dir, old, to, name) };
    if !matches!(quick, Err(Fail::OtherDisk)) { return quick }
    let from = crate::shelf::fd_path(dir).join(old);
    // Своё право удалить исходник проверяем до копирования, а не после него.
    rfs::accessat(dir, OsStr::new("."), rfs::Access::WRITE_OK, AtFlags::EACCESS)?;
    let (new, log) = copy_in(&from, to, name, exact, go)?;
    rfs::fsync(to)?;
    let same = log.iter().filter(|c| !c.dir).all(|c| fs::symlink_metadata(&c.path).is_ok_and(|m| crate::catalog::version(&m) == c.version));
    if !same { return Err(Fail::Io("пока шло копирование, исходник изменился: он остался на месте, копия рядом с новым местом готова".into())) }
    // Удаляем ровно то, что скопировали. Появилось что-то новое — папка не опустеет и останется.
    for c in &log { if c.dir { fs::remove_dir(&c.path)? } else { fs::remove_file(&c.path)? } }
    Ok(new)
}
