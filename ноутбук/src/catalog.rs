//! Explicit, live traversal. No root grants, persistent server index or follow-symlink walk.
use crate::{proto::Kind, shelf::{Fail, Res, Shelf, fd_path, mtime_ms}};
use aws_lc_rs::digest::{Context, SHA256};
use rustix::fs::{OFlags,Mode,ResolveFlags,openat2,CWD};
use serde_json::{Value, json};
use std::{
    collections::{HashMap, HashSet},
    fs::{self, File, Metadata},
    io::{BufReader, Read, Seek},
    os::unix::fs::MetadataExt,
    time::{Instant, UNIX_EPOCH},
};

// Local hint only. Birth time reduces inode reuse ambiguity where supported.
pub fn identity(m: &Metadata) -> String {
    let born = m.created().ok().and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |t| t.as_nanos());
    format!("{:x}-{:x}-{born:x}", m.dev(), m.ino())
}

pub fn version(m: &Metadata) -> String {
    format!("{}-{:x}-{:x}-{:x}-{:x}-{:x}", identity(m), m.len(),
            m.mtime(), m.mtime_nsec(), m.ctime(), m.ctime_nsec())
}

pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn scoped(s: &Shelf, path: &str, flags: OFlags) -> Res<std::os::fd::OwnedFd> {
    let spot = s.at(path)?;
    let fence = ResolveFlags::NO_SYMLINKS | ResolveFlags::NO_MAGICLINKS;
    let root = openat2(CWD, &spot.root.path, OFlags::PATH | OFlags::DIRECTORY | OFlags::CLOEXEC,
                       Mode::empty(), fence)?;
    let rel = if spot.rel.as_os_str().is_empty() {std::path::Path::new(".")} else {spot.rel.as_path()};
    Ok(openat2(root, rel, flags | OFlags::CLOEXEC, Mode::empty(), fence | ResolveFlags::BENEATH)?)
}

fn regular(s: &Shelf, path: &str, expected: &str) -> Res<File> {
    let fd = scoped(s,path,OFlags::PATH)?;
    let m = fs::metadata(fd_path(&fd))?;
    if !m.is_file() || version(&m) != expected { return Err(Fail::Denied) }
    Ok(File::open(fd_path(&fd))?)
}

fn digest(file: &mut File, expected: &str, mut stop: impl FnMut() -> bool) -> Res<String> {
    file.rewind()?;
    let mut h = Context::new(&SHA256);
    let mut buf = vec![0; 256 * 1024];
    loop {
        if stop() { return Err(Fail::Denied) }
        let n = file.read(&mut buf)?;
        if n == 0 { break }
        h.update(&buf[..n]);
    }
    if version(&file.metadata()?) != expected { return Err(Fail::Io("Файл изменился".into())) }
    Ok(hex(h.finish().as_ref()))
}

fn attributes(f: &File) -> Vec<String> {
    let mut buf = vec![0u8; 65536];
    let Ok(n) = rustix::fs::flistxattr(f, &mut buf[..]) else { return vec![] };
    buf[..n].split(|b| *b == 0).filter_map(|b| std::str::from_utf8(b).ok())
        .filter(|s| s.starts_with("user.")).map(String::from).collect()
}

fn media(f: &File) -> Option<Value> {
    use std::process::{Command, Stdio};
    // Only pass the already opened file. Do not follow playlists or external references.
    let out = Command::new("timeout").args(["-k","1","8","ffprobe","-v","error",
        "-protocol_whitelist","file","-format_whitelist",
        "mov,mp4,m4a,3gp,3g2,mj2,matroska,webm,ogg,avi,mp3,flac,wav,aac,mpegts",
        "-show_entries","format=duration,bit_rate:stream=codec_name,codec_type,width,height,sample_rate,channels",
        "-of","json","/proc/self/fd/0"]).stdin(Stdio::from(f.try_clone().ok()?))
        .stderr(Stdio::null()).output().ok()?;
    if !out.status.success() || out.stdout.len()>65536 { return None }
    serde_json::from_slice(&out.stdout).ok()
}

pub fn inspect(s: &Shelf, path: &str, hash: bool) -> Res<Value> {
    let fd = scoped(s,path,OFlags::PATH)?;
    let m = fs::metadata(fd_path(&fd))?;
    if !m.is_file() && !m.is_dir() { return Err(Fail::Denied) }
    let v = version(&m);
    let mut info = json!({
        "identity":identity(&m), "version":v, "size":m.len(), "mtime":mtime_ms(&m),
        "mode":format!("{:04o}",m.mode() & 0o7777), "uid":m.uid(), "gid":m.gid(),
        "links":m.nlink(), "allocated":m.blocks().saturating_mul(512),
        "atime":m.atime(), "mime":if m.is_dir() {"inode/directory"} else {Kind::mime(path)}
    });
    if !m.is_file() { return Ok(info) }
    let mut f = regular(s, path, &v)?;
    if hash {
        info["sha256"] = json!(digest(&mut f, &v, || false)?);
    } else {
        info["xattrs"] = json!(attributes(&f));
        if matches!(Kind::of(path),Kind::Video | Kind::Audio) {
            info["media"] = media(&f).unwrap_or(Value::Null);
        }
    }
    if !hash && Kind::of(path) == Kind::Image && m.len() < 64 * 1024 * 1024 {
        if let Ok(reader) = image::ImageReader::new(BufReader::new(&mut f)).with_guessed_format()
            && let Ok((w,h)) = reader.into_dimensions() {
            info["pixels"] = json!(format!("{w} × {h}"));
        }
        f.rewind()?;
        if let Ok(exif) = exif::Reader::new().read_from_container(&mut BufReader::new(&mut f)) {
            for field in exif.fields().take(64) {
                let key = format!("EXIF {}", field.tag);
                info[key.as_str()] = json!(field.display_value().with_unit(&exif).to_string().chars().take(256).collect::<String>());
            }
        }
    } else if !hash && matches!(Kind::of(path), Kind::Text | Kind::Web) {
        let mut sample = Vec::new();
        f.take(65536).read_to_end(&mut sample)?;
        info["encoding"] = json!(if std::str::from_utf8(&sample).is_ok() {"UTF-8 (начало)"} else {"не определена"});
    }
    Ok(info)
}

fn fold(s: &str) -> String { s.to_lowercase().replace('ё', "е") }

fn matches(term: &str, path: &str, kind: Kind, m: &Metadata) -> bool {
    let name = path.rsplit('/').next().unwrap_or_default();
    match term.split_once(':') {
        Some(("ext", x)) => name.rsplit_once('.').is_some_and(|(_, ext)| ext == x),
        Some(("type", x)) => format!("{kind:?}").to_lowercase() == x,
        Some(("min", x)) => x.parse::<u64>().is_ok_and(|n| m.len() >= n),
        Some(("max", x)) => x.parse::<u64>().is_ok_and(|n| m.len() <= n),
        Some(("after", x)) => x.parse::<i64>().is_ok_and(|n| mtime_ms(m) >= n),
        Some(("unused", x)) => x.parse::<i64>().is_ok_and(|n| m.is_file() && m.atime() < n),
        Some(("before", x)) => x.parse::<i64>().is_ok_and(|n| mtime_ms(m) < n),
        Some(("uid", x)) => x.parse::<u32>() == Ok(m.uid()),
        Some(("id", x)) => identity(m) == x,
        Some(("mime", x)) => Kind::mime(name).contains(x),
        None if term == "*" => true,
        Some(("text", _)) => !m.is_dir(),
        _ => path.contains(term),
    }
}

fn contains(s: &Shelf, path: &str, m: &Metadata, terms: &[&str]) -> Res<bool> {
    if terms.is_empty() { return Ok(true) }
    if m.len() > 8 * 1024 * 1024 { return Err(Fail::Denied) }
    let f = regular(s, path, &version(m))?;
    let mut txt = String::new();
    f.take(8 * 1024 * 1024 + 1).read_to_string(&mut txt)?;
    let txt = fold(&txt);
    Ok(terms.iter().all(|w| txt.contains(*w)))
}

pub fn scan(s: &Shelf, root: &str, query: &str, audit: bool, stop: impl Fn() -> bool,
            mut emit: impl FnMut(Value) -> bool) {
    let q = fold(query);
    let terms: Vec<_> = q.split_whitespace().collect();
    let text: Vec<_> = terms.iter().filter_map(|t| t.strip_prefix("text:")).collect();
    let mut todo: Vec<_> = if root.is_empty() {
        s.roots.iter().map(|r| r.id.clone()).collect()
    } else { vec![root.to_owned()] };
    let mut dirs = HashSet::new();
    let mut seen = HashSet::new();
    let mut sizes: HashMap<u64, Vec<(String,String)>> = HashMap::new();
    let mut types = HashMap::<String,u64>::new();
    let (mut count, mut skipped, mut hits, mut bytes) = (0u64, 0u64, 0u64, 0u64);
    let mut last = Instant::now();
    let mut examples = Vec::new();
    while let Some(parent) = todo.pop() {
        if stop() { return }
        let Ok(fd) = scoped(s,&parent,OFlags::RDONLY | OFlags::DIRECTORY) else { skipped += 1; continue };
        let Ok(dm) = fs::metadata(fd_path(&fd)) else { skipped += 1; continue };
        if !dirs.insert((dm.dev(),dm.ino())) { continue }
        let Ok(entries) = fs::read_dir(fd_path(&fd)) else { skipped += 1; continue };
        for entry in entries {
            if stop() { return }
            if last.elapsed().as_secs() >= 1 {
                if !emit(json!({"visited":count,"skipped":skipped})) { return }
                last = Instant::now();
            }
            let Ok(e) = entry else { skipped += 1; continue };
            let Ok(name) = e.file_name().into_string() else { skipped += 1; continue };
            if name.starts_with(".polka-") { continue }
            let path = format!("{parent}/{name}");
            let Ok(spot) = s.at(&path) else { continue };
            if matches!(spot.real().to_str(), Some("/proc" | "/dev" | "/sys" | "/run/credentials")) { continue }
            let Ok(m) = e.metadata() else { skipped += 1; continue };
            if !m.is_dir() && !m.is_file() { continue }
            if m.is_dir() { todo.push(path.clone()) }
            count += 1;
            let kind = if m.is_dir() { Kind::Folder } else { Kind::of(&name) };
            let rel = path.split_once('/').map_or(&path[..], |(_,rel)|rel);
            let lower = if root.is_empty() && spot.root.path != std::path::Path::new("/") {
                fold(&format!("{}/{rel}",spot.root.name))
            } else {fold(rel)};
            if !terms.iter().all(|t| matches(t,&lower,kind,&m)) { continue }
            match contains(s,&path,&m,&text) {
                Ok(true) => {}
                Ok(false) => continue,
                Err(_) => { skipped += 1; continue }
            }
            hits += 1;
            if audit && m.is_file() && seen.insert((m.dev(),m.ino())) {
                bytes = bytes.saturating_add(m.len());
                let bucket = types.entry(format!("{kind:?}")).or_default();
                *bucket = bucket.saturating_add(m.len());
                sizes.entry(m.len()).or_default().push((path.clone(),version(&m)));
            }
            if !audit && !emit(json!({"parent":parent,"name":name,"size":m.len(),
                "kind":kind as i32,"mtime":mtime_ms(&m),"identity":identity(&m),"version":version(&m)})) { return }
        }
    }
    let (mut extra, mut unique, mut groups) = (0u64,0u64,0u64);
    let mut checked = 0u64;
    for (size, files) in sizes {
        if files.len()==1 { unique+=1; if examples.len()<30 { examples.push(files[0].0.clone()); } continue }
        let mut by_hash = HashMap::<String,Vec<String>>::new();
        for (path,v) in files {
            if stop() { return }
            let mut cancelled = false;
            let outcome = regular(s,&path,&v).and_then(|mut f| digest(&mut f,&v,|| {
                if last.elapsed().as_secs() >= 1 {
                    cancelled = !emit(json!({"visited":count,"skipped":skipped,"checked":checked}));
                    last=Instant::now();
                }
                cancelled || stop()
            }));
            if cancelled || stop() { return }
            checked+=1;
            match outcome {
                Ok(hash) => by_hash.entry(hash).or_default().push(path),
                Err(_) => skipped+=1,
            }
        }
        for paths in by_hash.into_values() {
            if paths.len()==1 { unique+=1; if examples.len()<30 { examples.push(paths[0].clone()); } continue }
            groups+=1;
            extra=extra.saturating_add(size.saturating_mul((paths.len()-1) as u64));
            if !emit(json!({"copies":paths.iter().take(30).collect::<Vec<_>>(),"copies_total":paths.len(),"size":size})) { return }
        }
    }
    emit(json!({"end":true, "visited":count,"skipped":skipped,"hits":hits,
        "examples":examples,"types":types,"bytes":bytes,"extra":extra,"unique":unique,"groups":groups}));
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::shelf::RootDir;
    use std::os::unix::fs::symlink;

    fn run(s: &Shelf, q: &str, audit: bool) -> Vec<Value> {
        let mut rows = vec![];
        scan(s,"",q,audit,||false,|row| {rows.push(row); true});
        rows
    }

    #[test]
    fn selected_roots_and_renames() {
        let t = tempfile::tempdir().unwrap();
        let mut s = Shelf {roots:vec![]};
        for id in ["a","b"] {
            let path = t.path().join(id);
            fs::create_dir(&path).unwrap();
            fs::write(path.join("test.txt"), "Ёж").unwrap();
            s.roots.push(RootDir{id:id.into(),name:id.into(),path});
        }
        assert_eq!(s.find("", "test.txt").unwrap().entries.len(), 2);
        let old = inspect(&s,"a/test.txt",true).unwrap();
        s.rename("a/test.txt","new.txt").unwrap();
        let new = inspect(&s,"a/new.txt",true).unwrap();
        assert_eq!(old["identity"],new["identity"]);
        assert_eq!(old["sha256"],new["sha256"]);
        fs::write(t.path().join("secret.txt"), "Ёж").unwrap();
        symlink(t.path(), t.path().join("a/link")).unwrap();
        assert!(inspect(&s,"a/link/secret.txt",true).is_err());
        let rows = run(&s,"ext:txt text:еж min:2 max:4 type:text",false);
        assert_eq!(rows.last().unwrap()["hits"],2);
        fs::hard_link(t.path().join("a/new.txt"),t.path().join("a/same.txt")).unwrap();
        let rows = run(&s,"*",true);
        assert_eq!(rows.last().unwrap()["extra"],4);
        assert_eq!(rows.last().unwrap()["groups"],1);
    }

    #[test]
    fn complete_scan_and_stop() {
        let t=tempfile::tempdir().unwrap();
        let s=Shelf{roots:vec![RootDir{id:"r".into(),name:"r".into(),path:t.path().into()}]};
        for i in 0..550 { fs::write(t.path().join(i.to_string()),"abc").unwrap(); }
        assert_eq!(run(&s,"*",false).last().unwrap()["hits"],550);
        assert_eq!(inspect(&s,"r/0",true).unwrap()["sha256"],
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        scan(&s,"","*",false,||true,|_|panic!("cancel ignored"));
    }
}
