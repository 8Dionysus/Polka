//! Файлы. Каждый путь открывает само ядро с запретом выйти за открытую папку (openat2, RESOLVE_BENEATH),
//! поэтому ни «..», ни ссылка наружу не выведут телефон туда, куда его не звали.
use crate::{config::{Config, home, state_dir}, haul::{self, Progress}, places, proto::{Entry, Kind, Listing}};
use rustix::{fd::{AsRawFd, OwnedFd}, fs::{self as rfs, AtFlags, Mode, OFlags, RenameFlags, ResolveFlags}, io::Errno};
use std::{fs, io, os::unix::{ffi::OsStrExt, fs::{DirBuilderExt, MetadataExt}}, path::{Path, PathBuf}, time::{Duration, Instant, UNIX_EPOCH}};

#[derive(Debug)]
pub enum Fail { NotFound, Exists, Denied, Full, OtherDisk, BadName, IntoItself, Io(String) }
pub type Res<T> = Result<T, Fail>;

impl From<Errno> for Fail {
    fn from(e: Errno) -> Self {
        match e {
            Errno::NOENT | Errno::NOTDIR => Fail::NotFound,
            Errno::EXIST | Errno::NOTEMPTY => Fail::Exists,
            Errno::ACCESS | Errno::PERM | Errno::LOOP => Fail::Denied,
            Errno::NOSPC | Errno::DQUOT => Fail::Full,
            // openat2 отвечает EXDEV и на попытку выйти наружу; переименование — на другой диск.
            Errno::XDEV => Fail::OtherDisk,
            Errno::NAMETOOLONG => Fail::BadName,
            Errno::INVAL => Fail::IntoItself,
            e => Fail::Io(e.to_string()),
        }
    }
}
impl From<io::Error> for Fail {
    fn from(e: io::Error) -> Self {
        e.raw_os_error().map(|c| Errno::from_raw_os_error(c).into()).unwrap_or_else(|| Fail::Io(e.to_string()))
    }
}

#[derive(Clone)]
pub struct RootDir { pub id: String, pub name: String, pub path: PathBuf }
#[derive(Clone)]
pub struct Shelf { pub roots: Vec<RootDir> }

/// Место на полке: открытая папка и путь внутри неё, уже проверенный по частям.
#[derive(Clone)]
pub struct Spot<'a> { pub root: &'a RootDir, pub rel: PathBuf }

/// Путь через номер процесса, а не `self`: так его откроет и помощник вроде ffmpeg.
pub fn fd_path(fd: &OwnedFd) -> PathBuf { PathBuf::from(format!("/proc/{}/fd/{}", std::process::id(), fd.as_raw_fd())) }

/// Начало имени у недописанных файлов: их не показываем и трогать не даём.
const TEMP: &str = ".polka-";

pub fn good_name(name: &str) -> Res<&str> {
    let bad = name.is_empty() || name == "." || name == ".." || name.starts_with(TEMP) || name.len() > 255
        || name.contains(['/', '\0']) || name.trim() != name || name.chars().any(char::is_control);
    if bad { Err(Fail::BadName) } else { Ok(name) }
}

pub fn mtime_ms(m: &fs::Metadata) -> i64 {
    m.modified().ok().and_then(|t| t.duration_since(UNIX_EPOCH).ok()).map_or(0, |d| d.as_millis() as i64)
}

impl Spot<'_> {
    pub fn open(&self, flags: OFlags) -> Res<OwnedFd> {
        let root = rfs::open(&self.root.path, OFlags::PATH | OFlags::DIRECTORY | OFlags::CLOEXEC, Mode::empty())?;
        let rel = if self.rel.as_os_str().is_empty() { Path::new(".") } else { &self.rel };
        // Когда открыт весь ноутбук, выходить некуда, и обычные ссылки должны работать.
        let fence = if self.root.path == Path::new("/") { ResolveFlags::IN_ROOT } else { ResolveFlags::BENEATH };
        Ok(rfs::openat2(root, rel, flags | OFlags::CLOEXEC, Mode::empty(), fence | ResolveFlags::NO_MAGICLINKS)?)
    }
    pub fn dir(&self) -> Res<OwnedFd> { self.open(OFlags::RDONLY | OFlags::DIRECTORY) }
    /// Папка, где лежит вещь, и её имя. Саму открытую папку так не взять: удалить её нельзя.
    pub fn split(&self) -> Res<(OwnedFd, &str)> {
        let name = self.rel.file_name().and_then(|n| n.to_str()).ok_or(Fail::Denied)?;
        let up = Spot { root: self.root, rel: self.rel.parent().unwrap_or(Path::new("")).into() };
        Ok((up.dir()?, name))
    }
    pub fn real(&self) -> PathBuf { self.root.path.join(&self.rel) }
}

/// «отчёт.pdf» → «отчёт (2).pdf»
pub fn numbered(name: &str, n: u32) -> String {
    if n < 2 { return name.into() }
    match name.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() && ext.len() <= 8 => format!("{stem} ({n}).{ext}"),
        _ => format!("{name} ({n})"),
    }
}

/// Переставить без затирания: занято имя — берём следующее.
pub fn place(from: &OwnedFd, old: &str, to: &OwnedFd, name: &str) -> Res<String> {
    for n in 1..1000 {
        let new = numbered(name, n);
        match rfs::renameat_with(from, old, to, &new, RenameFlags::NOREPLACE) {
            Ok(()) => return Ok(new),
            Err(Errno::EXIST) => continue,
            Err(e) => return Err(e.into()),
        }
    }
    Err(Fail::Exists)
}

impl Shelf {
    pub fn new(cfg: &Config) -> Self {
        Self { roots: cfg.folders.iter().map(|f| RootDir { id: f.id.clone(), name: f.name.clone(), path: f.path.clone() }).collect() }
    }

    pub fn at(&self, addr: &str) -> Res<Spot<'_>> {
        let mut parts = addr.split('/').filter(|s| !s.is_empty());
        let id = parts.next().ok_or(Fail::NotFound)?;
        let root = self.roots.iter().find(|r| r.id == id).ok_or(Fail::NotFound)?;
        let mut rel = PathBuf::new();
        for p in parts {
            if p == "." || p == ".." || p.starts_with(TEMP) || p.contains('\0') { return Err(Fail::Denied) }
            rel.push(p);
        }
        let spot = Spot { root, rel };
        // Ключи и список знакомых телефонов самой Полки через неё не достать.
        if spot.real().starts_with(state_dir()) { return Err(Fail::Denied) }
        Ok(spot)
    }

    fn entry(&self, dir: &Spot, e: &fs::DirEntry, until: Instant) -> Option<Entry> {
        let name = e.file_name().to_str()?.to_owned();
        if name.starts_with(TEMP) { return None }
        let mut meta = e.metadata().ok()?;
        if meta.is_symlink() && dir.root.path == Path::new("/") {
            meta = fs::metadata(e.path()).ok()?;
        } else if meta.is_symlink() {
            let s = Spot { root: dir.root, rel: dir.rel.join(&name) };
            meta = fs::metadata(fd_path(&s.open(OFlags::PATH).ok()?)).ok()?;
        }
        let folder = meta.is_dir();
        if !folder && !meta.is_file() { return None }
        let count = if folder && Instant::now() > until { u32::MAX } else if folder {
            fs::read_dir(e.path()).map_or(0, |d| d.flatten()
                .filter(|x| x.file_name().as_bytes().first() != Some(&b'.')).take(10_000).count() as u32)
        } else { 0 };
        Some(Entry {
            kind: if folder { Kind::Folder } else { Kind::of(&name) } as i32,
            size: if folder { 0 } else { meta.len() },
            identity: crate::catalog::identity(&meta), version: crate::catalog::version(&meta),
            mtime: mtime_ms(&meta), name, count, parent: String::new(),
        })
    }

    pub fn list(&self, addr: &str) -> Res<Listing> {
        let spot = self.at(addr)?;
        let fd = spot.dir()?;
        // Число вещей в подпапках — приятная мелочь; ждать его дольше мгновения не стоит.
        let until = Instant::now() + Duration::from_millis(60);
        let entries = fs::read_dir(fd_path(&fd))?.flatten().filter_map(|e| self.entry(&spot, &e, until)).collect();
        let v = rfs::fstatvfs(&fd)?;
        Ok(Listing { entries, free: v.f_bavail * v.f_frsize })
    }

    /// Лексический поиск по именам и путям: частный индекс, доступный системный
    /// указатель и короткий живой обход для новых объектов.
    pub fn find(&self, addr: &str, query: &str) -> Res<Listing> {
        let whole = self.roots.iter().find(|r| r.path == Path::new("/"));
        if addr.is_empty() && whole.is_none() {
            let mut out = Listing::default();
            let mut first_error = None;
            let mut reachable = false;
            for root in &self.roots {
                if root.id.is_empty() { continue }
                match self.find(&root.id, query) {
                    Ok(mut page) => { reachable = true; out.entries.append(&mut page.entries); }
                    Err(e) => { first_error.get_or_insert(e); }
                }
            }
            if !reachable { return Err(first_error.unwrap_or(Fail::NotFound)) }
            out.entries.sort_by_key(|e| std::cmp::Reverse(e.mtime));
            out.entries.truncate(500);
            return Ok(out)
        }
        let spot = match (addr, whole) { ("", Some(r)) => Spot { root: r, rel: PathBuf::new() }, _ => self.at(addr)? };
        spot.dir()?;
        if query.len()>1024{return Err(Fail::BadName)}
        let words: Vec<String> = fold(query).split_whitespace().map(str::to_owned).collect();
        if words.len()>32{return Err(Fail::BadName)}
        if words.is_empty() { return Ok(Listing::default()) }
        let base = spot.real();
        // Pin the configured share once. A stale/dangling index hit may
        // never turn into a path that escapes through a symbolic component.
        let root=rfs::openat2(rfs::CWD,&spot.root.path,OFlags::PATH|OFlags::DIRECTORY|OFlags::CLOEXEC,Mode::empty(),ResolveFlags::NO_SYMLINKS|ResolveFlags::NO_MAGICLINKS)?;
        let fence=if spot.root.path==Path::new("/"){ResolveFlags::IN_ROOT}else{ResolveFlags::BENEATH};
        // Порядок мест — как на ноутбуке: находка в «Документах» выше такой же в служебной папке.
        let order: Vec<PathBuf> = places::list(self).into_iter().filter(|p| p.role != crate::proto::Role::Disk as i32).map(|p| p.path.into()).collect();
        let (live, index) = std::thread::scope(|s| {
            let index = s.spawn(|| {
                let databases=crate::search_index::databases(&base,&self.roots);
                std::thread::scope(|t|{
                    let system=t.spawn(|| indexed(&base,&words,None));
                    let mut own=if databases.is_empty(){vec![]}else{
                        let names=databases.iter().map(|p|p.to_string_lossy()).collect::<Vec<_>>().join(":");
                        indexed(&base,&words,Some(&names))
                    };
                    own.extend(system.join().unwrap_or_default());own
                })
            });
            // Обход ограничен временем и явно открытым корнем. Подключённые диски и
            // вложенные подтома получают собственные точки старта: same_file_system
            // иначе не переходит границу st_dev, в том числе внутри одного Btrfs SSD.
            let mut areas: Vec<PathBuf> = places::search_mounts(&base);
            if base == Path::new("/") { areas.extend(order.iter().take(6).cloned()); }
            else { areas.insert(0, base.clone()); }
            let mut roots = std::collections::HashSet::new();
            areas.retain(|p| roots.insert(p.clone()) && p.strip_prefix(&spot.root.path).ok().is_some_and(|rel| {
                Spot { root: spot.root, rel: rel.into() }.dir().is_ok()
            }));
            (walk(&areas, &base, &words), index.join().unwrap_or_default())
        });
        let mut seen = std::collections::HashSet::new();
        let mut hits: Vec<_> = live.into_iter().chain(index).filter(|p| seen.insert(p.clone())).filter_map(|p| {
            let name = p.file_name()?.to_str()?.to_owned();
            if name.starts_with(TEMP) || p.starts_with(state_dir()) { return None }
            if !path_matches(&p,&base,&words){return None}
            let target=p.strip_prefix(&spot.root.path).ok()?;
            if target.components().any(|c|c.as_os_str().as_bytes().starts_with(TEMP.as_bytes())){return None}
            // Validate all intermediate components and the currently existing
            // object with the same kernel fence used for authorized access.
            let fd=rfs::openat2(&root,target,OFlags::PATH|OFlags::CLOEXEC,Mode::empty(),fence|ResolveFlags::NO_SYMLINKS|ResolveFlags::NO_MAGICLINKS).ok()?;
            let m = fs::metadata(fd_path(&fd)).ok()?;
            if !m.is_dir() && !m.is_file() { return None }
            let up = p.parent()?;
            let rel = up.strip_prefix(&spot.root.path).ok()?.to_str()?;
            let buried = up.components().filter(|c| c.as_os_str().as_bytes().first() == Some(&b'.')).count().min(1)
                + up.starts_with("/abyss/Backups") as usize * 2 + up.components().any(|c| matches!(c.as_os_str().to_str(), Some("node_modules" | "target" | "__pycache__"))) as usize;
            let rank = order.iter().enumerate().filter(|(_, o)| up.starts_with(o)).max_by_key(|(_, o)| o.as_os_str().len()).map_or(99, |(i, _)| i);
            let direct = fold(&name);
            Some(((buried, !words.iter().all(|w| direct.contains(w)), !direct.starts_with(&words[0]), rank, std::cmp::Reverse(mtime_ms(&m))), Entry {
                kind: if m.is_dir() { Kind::Folder } else { Kind::of(&name) } as i32,
                size: if m.is_dir() { 0 } else { m.len() }, identity: crate::catalog::identity(&m), version: crate::catalog::version(&m),
                mtime: mtime_ms(&m), count: u32::MAX, name,
                parent: if rel.is_empty() { spot.root.id.clone() } else { format!("{}/{rel}", spot.root.id) },
            }))
        }).collect();
        hits.sort_by(|a, b| a.0.cmp(&b.0));
        hits.truncate(500);
        Ok(Listing { entries: hits.into_iter().map(|h| h.1).collect(), free: 0 })
    }

    pub fn mkdir(&self, addr: &str, name: &str) -> Res<String> {
        let dir = self.at(addr)?.dir()?;
        rfs::mkdirat(&dir, good_name(name)?, Mode::from_raw_mode(0o755))?;
        Ok(name.into())
    }
    pub fn rename(&self, addr: &str, name: &str) -> Res<String> {
        let spot = self.at(addr)?;
        let (dir, old) = spot.split()?;
        rfs::renameat_with(&dir, old, &dir, good_name(name)?, RenameFlags::NOREPLACE)?;
        Ok(name.into())
    }
    pub fn relocate(&self, addr: &str, dest: &str, go: &Progress) -> Res<String> {
        let spot = self.at(addr)?;
        let (from, name) = spot.split()?;
        let to = self.at(dest)?.dir()?;
        let (a, b) = (rfs::fstat(&from)?, rfs::fstat(&to)?);
        if (a.st_dev, a.st_ino) == (b.st_dev, b.st_ino) { return Ok(name.into()) }
        haul::shift(&from, name, &to, name, false, go)
    }
    /// Restore both the old parent and the old basename, even if the forward move
    /// needed a numbered name. Refuse any new occupant at the original path.
    pub fn return_move(&self, addr: &str, dest: &str, go: &Progress) -> Res<String> {
        let (src_root, dst_root) = (self.at(addr)?, self.at(dest)?);
        let (from, old) = src_root.split()?;
        let (to, name) = dst_root.split()?;
        haul::shift(&from, old, &to, good_name(name)?, true, go)
    }
    pub fn duplicate(&self, addr: &str, dest: &str, go: &Progress) -> Res<String> {
        let spot = self.at(addr)?;
        let (from, name) = spot.split()?;
        haul::copy(&from, name, &self.at(dest)?.dir()?, go)
    }

    /// В корзину рабочего стола, по правилам freedesktop: оттуда видно и с ноутбука.
    pub fn trash(&self, addr: &str, go: &Progress) -> Res<String> {
        let spot = self.at(addr)?;
        let (dir, name) = spot.split()?;
        // Дом, диски и главные папки — опора системы: их с телефона не выбросить даже случайно.
        if places::list(self).iter().any(|p| Path::new(&p.path) == spot.real()) || home().starts_with(spot.real()) { return Err(Fail::Denied) }
        let stat = rfs::statat(&dir, name, AtFlags::SYMLINK_NOFOLLOW)?;
        let (bin, base) = trash_for(&spot.real(), stat.st_dev)?;
        let shown = base.as_ref().and_then(|top| spot.real().strip_prefix(top).ok().map(Path::to_path_buf)).unwrap_or(spot.real());
        let line = percent_encoding::percent_encode(shown.as_os_str().as_bytes(), PATH_SET);
        let stamp = local_stamp();
        let files = open_dir(&bin.join("files"))?;
        for n in 1..1000 {
            let new = numbered(name, n);
            let info = bin.join("info").join(format!("{new}.trashinfo"));
            // Запись о том, откуда вещь, создаётся первой: так велит правило, и так её нельзя потерять.
            match fs::OpenOptions::new().write(true).create_new(true).open(&info) {
                Ok(mut f) => io::Write::write_all(&mut f, format!("[Trash Info]\nPath={line}\nDeletionDate={stamp}\n").as_bytes())?,
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(e) => return Err(e.into()),
            }
            if rfs::statat(&files, &new, AtFlags::SYMLINK_NOFOLLOW).is_ok() { let _ = fs::remove_file(&info); continue }
            return match haul::shift(&dir, name, &files, &new, true, go) {
                Ok(_) => Ok(bin.join("files").join(new).to_string_lossy().into_owned()),
                // Если копия в корзине всё-таки есть, запись о ней оставляем: по ней вещь можно вернуть.
                Err(e) => { if rfs::statat(&files, &new, AtFlags::SYMLINK_NOFOLLOW).is_err() { let _ = fs::remove_file(&info); } Err(e) }
            }
        }
        Err(Fail::Exists)
    }

    /// Вернуть из корзины туда, где лежало. `addr` — прежний адрес, `slot` — то, что ответила `trash`.
    pub fn restore(&self, addr: &str, slot: &str, go: &Progress) -> Res<String> {
        let spot = self.at(addr)?;
        let (dir, name) = spot.split()?;
        let slot = Path::new(slot);
        let held = slot.file_name().and_then(|n| n.to_str()).ok_or(Fail::NotFound)?;
        // Принимаем только ту корзину, куда сами кладём, и только запись об этой самой вещи.
        let (own, base) = trash_for(&spot.real(), rfs::fstat(&dir)?.st_dev)?;
        if slot.parent() != Some(&own.join("files")) { return Err(Fail::Denied) }
        let info = own.join("info").join(format!("{held}.trashinfo"));
        let text = fs::read_to_string(&info)?;
        let path = text.lines().find_map(|l| l.strip_prefix("Path=")).ok_or(Fail::NotFound)?;
        let path = percent_encoding::percent_decode_str(path).decode_utf8_lossy();
        let was = base.map_or_else(|| PathBuf::from(&*path), |b| b.join(&*path));
        if was != spot.real() { return Err(Fail::Denied) }
        let back = haul::shift(&open_dir(&own.join("files"))?, held, &dir, name, false, go)?;
        let _ = fs::remove_file(info);
        Ok(back)
    }
}

fn open_dir(p: &Path) -> Res<OwnedFd> { Ok(rfs::open(p, OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC, Mode::empty())?) }

fn fold(s: &str) -> String { s.to_lowercase().replace('ё', "е") }

fn indexed(base: &Path, words: &[String], databases: Option<&str>) -> Vec<PathBuf> {
    let mut c = std::process::Command::new("timeout");
    c.args(["--kill-after=1s","0.8s","plocate","-i","-0","-l","6000"]);
    if let Some(db)=databases{c.args(["-d",db]);}
    c.arg("--");
    // Ограничим индекс выбранной папкой до ограничения числа ответов.
    if base != Path::new("/") {
        let mut scope = String::new();
        for ch in base.to_string_lossy().chars() { if matches!(ch, '*' | '?' | '[' | ']' | '\\') { scope.push('\\'); } scope.push(ch); }
        scope.push_str("/*");
        c.arg(scope);
    }
    // «отчет» должен найти и «отчёт»; служебные знаки шаблона в запросе — просто буквы.
    for w in words {
        let mut p = String::from("*");
        for ch in w.chars() { match ch { 'е' => p.push_str("[её]"), '*' | '?' | '[' | ']' | '\\' => { p.push('\\'); p.push(ch) } _ => p.push(ch) } }
        p.push('*');
        c.arg(p);
    }
    let Ok(out) = c.env("LC_ALL","C.UTF-8").stderr(std::process::Stdio::null()).output() else { return vec![] };
    if !out.status.success(){return vec![]}
    out.stdout.split(|b| *b == 0).filter_map(|p| std::str::from_utf8(p).ok()).map(PathBuf::from)
        .filter(|p| path_matches(p, base, words)).collect()
}

/// Ищем по имени и пути относительно выбранной папки, не по содержимому файла.
fn path_matches(path: &Path, base: &Path, words: &[String]) -> bool {
    path != base && path.strip_prefix(base).ok().and_then(Path::to_str).is_some_and(|p| {
        let p = fold(p); words.iter().all(|w| p.contains(w))
    })
}

fn walk(areas: &[PathBuf], base: &Path, words: &[String]) -> Vec<PathBuf> {
    let Some((first, more)) = areas.split_first() else { return vec![] };
    let mut b = ignore::WalkBuilder::new(first);
    more.iter().for_each(|p| { b.add(p); });
    let until = Instant::now() + Duration::from_millis(350);
    let (tx, rx) = std::sync::mpsc::channel();
    b.standard_filters(false).follow_links(false).same_file_system(true).threads(4).build_parallel().run(|| {
        let tx = tx.clone();
        Box::new(move |e| {
            if Instant::now() > until { return ignore::WalkState::Quit }
            if let Ok(e) = e && path_matches(e.path(), base, words) { let _ = tx.send(e.into_path()); }
            ignore::WalkState::Continue
        })
    });
    drop(tx);
    rx.into_iter().take(3000).collect()
}

const PATH_SET: &percent_encoding::AsciiSet = &percent_encoding::NON_ALPHANUMERIC
    .remove(b'/').remove(b'.').remove(b'-').remove(b'_').remove(b'~');

/// Корзина того же диска, где лежит вещь. Для диска, где дом, — домашняя; для остальных — в корне диска.
/// Если корень диска закрыт для записи, вещь едет в домашнюю: дольше, зато её можно вернуть.
fn trash_for(path: &Path, dev: u64) -> Res<(PathBuf, Option<PathBuf>)> {
    let share = std::env::var_os("XDG_DATA_HOME").map(PathBuf::from).unwrap_or_else(|| home().join(".local/share"));
    let ready = |bin: &Path| ["files", "info"].iter().try_for_each(|s| fs::DirBuilder::new().recursive(true).mode(0o700).create(bin.join(s)));
    fs::create_dir_all(&share)?;
    let own = share.join("Trash");
    if fs::metadata(&share)?.dev() != dev {
        let mut top = path.parent().ok_or(Fail::NotFound)?;
        while let Some(up) = top.parent() {
            if fs::metadata(up)?.dev() != dev { break }
            top = up;
        }
        let bin = top.join(format!(".Trash-{}", rustix::process::getuid().as_raw()));
        if ready(&bin).is_ok() { return Ok((bin, Some(top.into()))) }
    }
    ready(&own)?;
    Ok((own, None))
}

fn local_stamp() -> String {
    // Местное время без отдельной библиотеки часовых поясов.
    std::process::Command::new("date").arg("+%Y-%m-%dT%H:%M:%S").output().ok()
        .and_then(|o| String::from_utf8(o.stdout).ok()).map(|s| s.trim().to_owned()).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    fn shelf(dir: &Path) -> Shelf {
        Shelf { roots: vec![RootDir { id: "r".into(), name: "R".into(), path: dir.into() }] }
    }

    #[test]
    fn never_leaves_the_folder() {
        let t = tempfile::tempdir().unwrap();
        let root = t.path().join("open");
        fs::create_dir(&root).unwrap();
        fs::write(t.path().join("secret.txt"), "s").unwrap();
        fs::write(root.join(".hidden"), "h").unwrap();
        symlink(t.path(), root.join("up")).unwrap();
        symlink(t.path().join("secret.txt"), root.join("file")).unwrap();
        let s = shelf(&root);
        assert!(s.list("r/../").is_err());
        assert!(s.list("r/up").is_err());
        assert!(s.at("r/file").unwrap().open(OFlags::RDONLY).is_err());
        assert!(s.at("r/up/secret.txt").unwrap().open(OFlags::RDONLY).is_err());
        assert!(s.at("r/.polka-1").is_err());
        let names: Vec<_> = s.list("r").unwrap().entries.into_iter().map(|e| e.name).collect();
        assert_eq!(names, [".hidden"], "ссылки наружу не показываем");
        assert!(s.trash("r/up/secret.txt", &Progress::default()).is_err());
        assert!(s.trash("r", &Progress::default()).is_err(), "саму открытую папку удалить нельзя");
        assert!(t.path().join("secret.txt").exists());
    }

    #[test]
    fn never_overwrites() {
        let t = tempfile::tempdir().unwrap();
        fs::write(t.path().join("a.txt"), "1").unwrap();
        fs::write(t.path().join("b.txt"), "2").unwrap();
        fs::create_dir(t.path().join("d")).unwrap();
        fs::write(t.path().join("d/a.txt"), "3").unwrap();
        let s = shelf(t.path());
        assert!(matches!(s.rename("r/a.txt", "b.txt"), Err(Fail::Exists)));
        assert!(matches!(s.rename("r/a.txt", "../x"), Err(Fail::BadName)));
        assert_eq!(s.relocate("r/a.txt", "r/d", &Progress::default()).unwrap(), "a (2).txt");
        assert_eq!(fs::read_to_string(t.path().join("d/a.txt")).unwrap(), "3");
        assert_eq!(s.relocate("r/b.txt", "r", &Progress::default()).unwrap(), "b.txt");
        assert!(matches!(s.relocate("r/d", "r/d", &Progress::default()), Err(Fail::IntoItself)));
    }

    #[test]
    fn search_words_any_order_and_yo() {
        let t = tempfile::tempdir().unwrap();
        fs::create_dir_all(t.path().join("x/y")).unwrap();
        fs::write(t.path().join("x/y/Годовой отчёт 2026.pdf"), "").unwrap();
        let hits = shelf(t.path()).find("r", "2026 отчет").unwrap().entries;
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].parent, "r/x/y");
        // Название коллекции и имя дочернего файла могут быть совершенно разными.
        fs::create_dir_all(t.path().join("Коллекция рисунков")).unwrap();
        fs::write(t.path().join("Коллекция рисунков/001.png"), "").unwrap();
        let hits = shelf(t.path()).find("r", "коллекция рисунков").unwrap().entries;
        assert!(hits.iter().any(|e| e.name == "001.png" && e.parent == "r/Коллекция рисунков"));
    }

    /// Перенос с диска на диск: /dev/shm и домашний диск — разные файловые системы.
    #[test]
    fn across_disks_nothing_is_lost() {
        let a = tempfile::tempdir_in("/dev/shm").unwrap();
        let b = tempfile::tempdir_in(home()).unwrap();
        assert_ne!(fs::metadata(a.path()).unwrap().dev(), fs::metadata(b.path()).unwrap().dev());
        fs::create_dir_all(a.path().join("d/e")).unwrap();
        fs::write(a.path().join("d/e/f.bin"), vec![7u8; 3_000_000]).unwrap();
        symlink("e/f.bin", a.path().join("d/l")).unwrap();
        let s = Shelf { roots: vec![RootDir { id: "a".into(), name: "a".into(), path: a.path().into() }, RootDir { id: "b".into(), name: "b".into(), path: b.path().into() }] };
        let go = Progress::default();
        assert_eq!(s.duplicate("a/d", "b", &go).unwrap(), "d");
        assert!(a.path().join("d/e/f.bin").exists(), "копирование исходник не трогает");
        assert_eq!(s.relocate("a/d", "b", &go).unwrap(), "d (2)");
        assert!(!a.path().join("d").exists());
        assert_eq!(fs::read(b.path().join("d (2)/e/f.bin")).unwrap(), vec![7u8; 3_000_000]);
        assert_eq!(fs::read_link(b.path().join("d (2)/l")).unwrap(), Path::new("e/f.bin"));
        assert!(matches!(s.duplicate("b/d", "b/d/e", &go), Err(Fail::IntoItself)));
        assert_eq!(fs::read_dir(b.path()).unwrap().count(), 2, "временных остатков нет");
    }

    #[test]
    fn undo_numbered_move_does_not_displace_new_occupant() {
        let t = tempfile::tempdir().unwrap();
        let s = shelf(t.path());
        let go = Progress::default();
        fs::create_dir(t.path().join("dest")).unwrap();
        fs::write(t.path().join("a"), "old").unwrap();
        fs::write(t.path().join("dest/a"), "occupied").unwrap();
        let name = s.relocate("r/a","r/dest",&go).unwrap();
        let address = format!("r/dest/{name}");
        fs::write(t.path().join("a"), "new").unwrap();
        assert!(s.return_move(&address,"r/a",&go).is_err());
        assert_eq!(fs::read_to_string(t.path().join("a")).unwrap(),"new");
        fs::remove_file(t.path().join("a")).unwrap();
        s.return_move(&address,"r/a",&go).unwrap();
        assert_eq!(fs::read_to_string(t.path().join("a")).unwrap(),"old");
        assert_eq!(fs::read_to_string(t.path().join("dest/a")).unwrap(),"occupied");
    }

    #[test]
    fn names() {
        assert_eq!(numbered("a.tar", 2), "a (2).tar");
        assert_eq!(numbered("папка", 3), "папка (3)");
        for bad in ["", ".", "..", ".polka-x", "a/b", " a", "a\n"] { assert!(good_name(bad).is_err(), "{bad:?}") }
    }
}
