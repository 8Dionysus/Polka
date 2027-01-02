//! User-initiated local copies. No backup operation is exposed on the phone API.
use anyhow::{Context, Result, ensure, bail};
use rustix::fs::{renameat_with, RenameFlags, CWD, openat2, Mode, OFlags, ResolveFlags};
use serde::{Deserialize, Serialize};
use std::{
    fs::{self,File,OpenOptions}, io::{Read,Write}, os::unix::fs::{MetadataExt,OpenOptionsExt},
    collections::HashSet,
    path::{Path,PathBuf}, time::{SystemTime,UNIX_EPOCH},
};
use crate::catalog::{version,hex};

#[derive(Serialize,Deserialize,PartialEq,Eq,Debug)]
struct Record { path:String, sha256:Option<String> }

fn collect(from:&Path, to:Option<&Path>) -> Result<Vec<Record>> {
    let root=openat2(CWD,from,OFlags::PATH|OFlags::DIRECTORY|OFlags::CLOEXEC,
        Mode::empty(),ResolveFlags::NO_SYMLINKS)?;
    let mut seen=HashSet::new();
    let mut buf=vec![0;256*1024];
    let mut rows=vec![];
    let mut todo=vec![PathBuf::new()];
    while let Some(dir)=todo.pop() {
        let at=if dir.as_os_str().is_empty() {Path::new(".")} else {dir.as_path()};
        let folder=openat2(&root,at,OFlags::RDONLY|OFlags::DIRECTORY|OFlags::CLOEXEC,
            Mode::empty(),ResolveFlags::BENEATH|ResolveFlags::NO_SYMLINKS)?;
        let pinned=crate::shelf::fd_path(&folder);
        let here=fs::metadata(&pinned)?;
        ensure!(seen.insert((here.dev(),here.ino())),"Повторная точка монтирования: {}",at.display());
        for child in fs::read_dir(&pinned)? {
            let item=child?;
            let rel=dir.join(item.file_name());
            let path=rel.to_str().context("Нужны имена UTF-8")?.to_owned();
            let meta=item.metadata()?;
            if meta.is_dir() {
                if let Some(out)=to { fs::create_dir(out.join(&rel))?; }
                rows.push(Record{path,sha256:None});
                todo.push(rel);
                continue
            }
            ensure!(meta.is_file(),"Ссылка или специальный файл: {path}");
            let mut input=OpenOptions::new().read(true)
                .custom_flags((rustix::fs::OFlags::NOFOLLOW | rustix::fs::OFlags::NONBLOCK).bits() as i32)
                .open(item.path())?;
            ensure!(version(&meta)==version(&input.metadata()?),"Изменился {path}");
            let mut output=to.map(|out| OpenOptions::new().create_new(true).write(true).mode(0o600)
                .open(out.join(&rel))).transpose()?;
            let mut h=aws_lc_rs::digest::Context::new(&aws_lc_rs::digest::SHA256);
            loop {
                let n=input.read(&mut buf)?;
                if n==0 { break }
                h.update(&buf[..n]);
                if let Some(f)=&mut output { f.write_all(&buf[..n])?; }
            }
            ensure!(version(&meta)==version(&input.metadata()?),"Изменился {path}");
            if let Some(f)=output {
                f.set_modified(meta.modified()?)?;
                f.sync_all()?;
            }
            rows.push(Record{path,sha256:Some(hex(h.finish().as_ref()))});
        }
    }
    rows.sort_by(|a,b| a.path.cmp(&b.path));
    if let Some(out)=to {
        for row in rows.iter().rev().filter(|x|x.sha256.is_none()) {
            File::open(out.join(&row.path))?.sync_all()?;
        }
        File::open(out)?.sync_all()?;
    }
    Ok(rows)
}

pub fn run(op:&str,source:&Path,dest:Option<&Path>) -> Result<String> {
    let src=source.canonicalize()?;
    ensure!(src.is_dir(),"Выберите папку");
    let read=|| -> Result<Vec<Record>> {
        let manifest=src.join("manifest.json");
        ensure!(manifest.symlink_metadata()?.is_file() &&
                src.join("files").symlink_metadata()?.is_dir(),"Не копия Полки");
        Ok(serde_json::from_reader(File::open(manifest)?)?)
    };
    if op=="verify" {
        let expected=read()?;
        ensure!(expected==collect(&src.join("files"),None)?,"Копия повреждена");
        return Ok(format!("Проверено записей: {}",expected.len()))
    }
    let dest=dest.context("Выберите место назначения")?.canonicalize()?;
    ensure!(dest.is_dir() && !dest.starts_with(&src),"Нужна папка вне источника");
    let stamp=SystemTime::now().duration_since(UNIX_EPOCH)?.as_nanos();
    let final_path=dest.join(format!("Polka-{op}-{stamp}"));
    if op=="snapshot" {
        let status=std::process::Command::new("btrfs").args(["subvolume","snapshot","-r"])
            .arg(&src).arg(&final_path).status()?;
        ensure!(status.success(),"Нужен подтом Btrfs и доступ к снимкам");
        return Ok(final_path.display().to_string())
    }
    let stage=tempfile::Builder::new().prefix(".polka-").tempdir_in(&dest)?;
    let root=stage.path();
    fs::set_permissions(root, std::os::unix::fs::PermissionsExt::from_mode(0o700))?;
    match op {
        "backup" => {
            let files=root.join("files");
            fs::create_dir(&files)?;
            let rows=collect(&src,Some(&files))?;
            ensure!(rows==collect(&files,None)?,"Ошибка проверки записи");
            ensure!(rows==collect(&src,None)?,"Источник изменился");
            let mut f=File::create_new(root.join("manifest.json"))?;
            serde_json::to_writer(&mut f,&rows)?;
            f.sync_all()?;
        }
        "restore" => {
            let rows=read()?;
            ensure!(rows==collect(&src.join("files"),Some(root))? &&
                    rows==collect(root,None)?,"Копия повреждена");
        }
        _=>bail!("Неизвестная операция"),
    }
    File::open(root)?.sync_all()?;
    renameat_with(CWD,root,CWD,&final_path,RenameFlags::NOREPLACE)?;
    File::open(&dest)?.sync_all()?;
    let note=if src.metadata()?.dev()==dest.metadata()?.dev() {" (та же файловая система)"} else {""};
    Ok(format!("{}{note}",final_path.display()))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn roundtrip_and_corruption() {
        let dir=tempfile::tempdir().unwrap();
        let src=dir.path().join("src");
        fs::create_dir_all(src.join("empty")).unwrap();
        fs::write(src.join("test"),"one").unwrap();
        assert!(run("backup",&src,Some(&src)).is_err());
        let make=|op:&str,source:&Path| -> PathBuf {
            let result=run(op,source,Some(dir.path())).unwrap();
            result.split(" (та же").next().unwrap().into()
        };
        let copy=make("backup",&src);
        run("verify",&copy,None).unwrap();
        fs::write(src.join("test"),"two").unwrap();
        let restored=make("restore",&copy);
        assert!(restored.join("empty").is_dir());
        assert_eq!(fs::read_to_string(restored.join("test")).unwrap(),"one");
        assert_eq!(fs::read_to_string(src.join("test")).unwrap(),"two");
        fs::write(copy.join("files/test"),"bad").unwrap();
        assert!(run("verify",&copy,None).is_err());
        assert!(run("restore",&copy,Some(dir.path())).is_err());
        std::os::unix::fs::symlink(&copy,src.join("link")).unwrap();
        assert!(run("backup",&src,Some(dir.path())).is_err());
    }
}
