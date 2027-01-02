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

fn unescape(raw: &str) -> String {
    raw.replace("\\040", " ").replace("\\011","\t").replace("\\012","\n").replace("\\134","\\")
}

// Keep mount points, including separate subvolumes of the same backing device.
// Never expose a network server name or its mount options to the paired client.
fn mounts(text: &str) -> Vec<(String, PathBuf)> {
    let mut found: HashMap<PathBuf,String> = HashMap::new();
    for line in text.lines() {
        let Some((left,right)) = line.split_once(" - ") else {continue};
        let mut fields = left.split_ascii_whitespace();
        let Some(raw) = fields.nth(4) else {continue};
        let path = PathBuf::from(unescape(raw));
        let mut kind = right.split_ascii_whitespace();
        let (Some(fs),Some(src)) = (kind.next(),kind.next()) else {continue};
        if !(src.starts_with("/dev/") || matches!(fs,"nfs"|"nfs4"|"cifs"|"smb3"|"fuse.sshfs"|"davfs"|"9p"|"btrfs")) ||
            fs=="squashfs" || path.starts_with("/boot") || path.starts_with("/var/lib/containers") {continue}
        found.insert(path,fs.to_owned());
    }
    let mut pairs: Vec<_> = found.into_iter().map(|(path,fs)|(fs,path)).collect();
    pairs.sort_by(|a,b|a.1.cmp(&b.1));
    pairs
}

fn disk_mounts() -> Vec<(String, PathBuf)> {
    mounts(&fs::read_to_string("/proc/self/mountinfo").unwrap_or_default())
}

fn volume(shelf: &Shelf, addr: &str, path: &Path, fs: &str) -> Option<Place> {
    let spot = shelf.at(addr).ok()?;
    let name = path.file_name().map_or_else(||"Система".into(),|s|s.to_string_lossy().into_owned());
    let mut item = place(addr,name,path,Role::Disk);
    item.status = format!("{fs} · нет доступа");
    if let Ok(fd) = spot.dir() {
        let writable = rustix::fs::access(crate::shelf::fd_path(&fd),rustix::fs::Access::WRITE_OK).is_ok();
        item.status = format!("{fs} · {}",if writable {"чтение и запись"} else {"только чтение"});
        if let Ok(v) = rustix::fs::fstatvfs(&fd) {
            item.free=v.f_bavail.saturating_mul(v.f_frsize);
            item.total=v.f_blocks.saturating_mul(v.f_frsize);
        }
    }
    Some(item)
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
        let mounts = disk_mounts();
        for r in &shelf.roots {
            entries.push(place(&r.id, r.name.clone(), &r.path, Role::Bookmark));
            for (fs,p) in &mounts {
                let Ok(rel) = p.strip_prefix(&r.path) else { continue };
                let Some(rel) = rel.to_str() else { continue };
                let addr = if rel.is_empty() {r.id.clone()} else {format!("{}/{rel}",r.id)};
                if let Some(d) = volume(shelf,&addr,p,fs) { entries.push(d); }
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
    let disks = disk_mounts().into_iter().filter_map(|(fs,p)|volume(shelf,&at(&p),&p,&fs));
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

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn keeps_subvolumes_and_network_mounts() {
        let items=mounts(r"11 1 0:33 / / rw - btrfs /dev/nvme0n1 rw
12 1 0:34 /home /home rw - btrfs /dev/nvme0n1 rw
13 1 0:35 / /mnt/Our\040Files rw - cifs //server/share rw
14 1 0:36 / /proc rw - proc proc rw");
        assert_eq!(items.len(),3);
        assert_eq!(items[2],("cifs".into(),PathBuf::from("/mnt/Our Files")));
    }
}
