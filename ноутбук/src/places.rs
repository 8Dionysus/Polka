//! Места, с которых начинается экран телефона: тот же порядок, что в боковой панели «Файлов» на ноутбуке.
//! Переставили закладку там — переставилась и здесь.
use crate::{config::home, proto::{Place, Role}, shelf::Shelf};
use std::{collections::HashMap, fs, path::{Path, PathBuf}};

fn user_dirs() -> HashMap<PathBuf, Role> {
    let text = fs::read_to_string(home().join(".config/user-dirs.dirs")).unwrap_or_default();
    text.lines().filter_map(|l| {
        let (key, val) = l.trim().split_once('=')?;
        let role = match key {
            "XDG_DOCUMENTS_DIR" => Role::Documents, "XDG_MUSIC_DIR" => Role::Music, "XDG_PICTURES_DIR" => Role::Pictures,
            "XDG_VIDEOS_DIR" => Role::Videos, "XDG_DOWNLOAD_DIR" => Role::Downloads, _ => return None,
        };
        let path = PathBuf::from(val.trim_matches('"').replace("$HOME", home().to_str()?));
        (path != home()).then_some((path, role))
    }).collect()
}

fn bookmarks() -> Vec<(PathBuf, String)> {
    let text = fs::read_to_string(home().join(".config/gtk-3.0/bookmarks")).unwrap_or_default();
    text.lines().filter_map(|l| {
        let (uri, label) = l.split_once(' ').map_or((l, None), |(u, n)| (u, Some(n)));
        let path = PathBuf::from(percent_encoding::percent_decode_str(uri.strip_prefix("file://")?).decode_utf8().ok()?.into_owned());
        let name = label.map(str::to_owned).or_else(|| Some(path.file_name()?.to_str()?.to_owned()))?;
        path.is_dir().then_some((path, name))
    }).collect()
}

/// Настоящие диски и их точки монтирования; виртуальные и системные служебные ФС исключены.
fn disk_mounts() -> Vec<(String, PathBuf)> {
    let text = fs::read_to_string("/proc/self/mountinfo").unwrap_or_default();
    let mut found: Vec<(String, PathBuf)> = text.lines().filter_map(|l| {
        let (left, right) = l.split_once(" - ")?;
        let path = PathBuf::from(left.split(' ').nth(4)?.replace("\\040", " "));
        let mut r = right.split(' ');
        let (fs_, src) = (r.next()?, r.next()?);
        let real = (src.starts_with("/dev/") || matches!(fs_, "nfs" | "nfs4" | "cifs" | "smb3" | "fuse.sshfs" | "davfs" | "9p")) && !matches!(fs_, "squashfs" | "iso9660") && !path.starts_with("/boot") && !path.starts_with("/var");
        real.then(|| (src.to_owned(), path))
    }).collect();
    found.sort_by_key(|x| x.1.as_os_str().len());
    found
}

/// В обзоре один диск, в поиске — каждая видимая точка монтирования под выбранным корнем.
/// Btrfs-подтома могут иметь отдельный st_dev, даже на том же устройстве.
fn disks() -> Vec<PathBuf> {
    let mut found = disk_mounts();
    let mut seen = std::collections::HashSet::new();
    found.retain(|x| seen.insert(x.1.clone()));
    found.into_iter().map(|x| x.1).collect()
}

pub fn search_mounts(base: &Path) -> Vec<PathBuf> {
    disk_mounts().into_iter().filter_map(|(_, path)| {
        let rel = path.strip_prefix(base).ok()?;
        if rel.as_os_str().is_empty() || rel.components().any(|c| c.as_os_str().as_encoded_bytes().starts_with(b".")) { return None }
        // Для глобального поиска оставляем пользовательские диски, а не системные bind-точки.
        if base == Path::new("/") && (path.starts_with("/usr") || path.starts_with("/etc") || path.starts_with("/home")) { return None }
        Some(path)
    }).collect()
}

pub fn list(shelf: &Shelf) -> Vec<Place> {
    let Some(all) = shelf.roots.iter().find(|r| r.path == Path::new("/")) else {
        let mut entries = Vec::new();
        let mounts = disks();
        for r in &shelf.roots {
            entries.push(place(&r.id, r.name.clone(), &r.path, Role::Bookmark));
            for p in &mounts {
                let Ok(rel) = p.strip_prefix(&r.path) else { continue };
                let Some(rel) = rel.to_str() else { continue };
                let addr = if rel.is_empty() {r.id.clone()} else {format!("{}/{rel}",r.id)};
                if shelf.at(&addr).is_err() { continue }
                let mut d = place(&addr, p.file_name().unwrap_or_default().to_string_lossy().into_owned(), p, Role::Disk);
                if let Ok(v) = rustix::fs::statvfs(p) {
                    d.free = v.f_bavail * v.f_frsize;
                    d.total = v.f_blocks * v.f_frsize;
                }
                entries.push(d);
            }
        }
        return entries;
    };
    let at = |p: &Path| format!("{}{}", all.id, p.to_str().unwrap_or_default().trim_end_matches('/'));
    let known = user_dirs();
    let (mut main, mut rest) = (vec![place(&at(&home()), "Дом".into(), &home(), Role::Home)], vec![]);
    let marks = bookmarks();
    for (path, name) in &marks {
        match known.get(path) {
            Some(role) => main.push(place(&at(path), name.clone(), path, *role)),
            None => rest.push(place(&at(path), name.clone(), path, Role::Bookmark)),
        }
    }
    let disks = disks().into_iter().map(|p| {
        let name = if p == Path::new("/") { "Система".into() } else { p.file_name().unwrap_or_default().to_string_lossy().into_owned() };
        let mut d = place(&at(&p), name, &p, Role::Disk);
        if let Ok(v) = rustix::fs::statvfs(&p) { d.free = v.f_bavail * v.f_frsize; d.total = v.f_blocks * v.f_frsize }
        d
    });
    main.into_iter().chain(rest).chain(disks).collect()
}

fn place(addr: &str, name: String, path: &Path, role: Role) -> Place {
    Place { name, addr: addr.into(), role: role as i32, path: path.to_string_lossy().into_owned(), ..Default::default() }
}

/// Показывать ли скрытое, решает та же галочка, что и в «Файлах».
pub fn shows_hidden() -> bool {
    std::process::Command::new("gsettings").args(["get", "org.gnome.nautilus.preferences", "show-hidden-files"]).output()
        .is_ok_and(|o| o.stdout.starts_with(b"true"))
}
