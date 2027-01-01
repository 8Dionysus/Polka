//! Optional owner-only lexical indexes. No change to system plocate privileges.
//! The CLI explicitly registers a scope already shared by Polka. The service
//! refreshes only those scopes, never creates a new one on behalf of a phone.
use anyhow::{Context,Result,bail};
use rustix::{fs::{self as rfs,OFlags,Mode,ResolveFlags,FlockOperation,CWD},fd::OwnedFd,process::{self,Resource,Rlimit}};
use std::{fs,io::{Read,Write},os::unix::{fs::{DirBuilderExt,MetadataExt,PermissionsExt},process::CommandExt},path::{Path,PathBuf},process::{Command,Stdio},time::{Duration,SystemTime}};
use crate::{config::{Config,state_dir},shelf::{RootDir,fd_path}};

const MAX_DB:u64=256*1024*1024;
const MAX_SCOPES:usize=8;
pub const REFRESH:Duration=Duration::from_secs(30*60);
const PRUNE:&str=".git .hg .svn .snapshots snapshots .Trash .Trash-1000 .cache .gradle node_modules target build __pycache__ Backups backup backups";

fn nofollow_dir(p:&Path)->Result<OwnedFd>{
 Ok(rfs::openat2(CWD,p,OFlags::RDONLY|OFlags::DIRECTORY|OFlags::CLOEXEC,Mode::empty(),ResolveFlags::NO_SYMLINKS|ResolveFlags::NO_MAGICLINKS)?)
}
fn own_dir(p:&Path)->Result<OwnedFd>{
 let fd=nofollow_dir(p)?;let m=rfs::fstat(&fd)?;
 if m.st_uid!=process::getuid().as_raw()||m.st_mode&0o777!=0o700{bail!("каталог индекса должен принадлежать пользователю и иметь режим 0700")}
 Ok(fd)
}
fn own_file(p:&Path,limit:u64)->Result<fs::File>{
 let fd=rfs::openat2(CWD,p,OFlags::RDONLY|OFlags::NONBLOCK|OFlags::CLOEXEC,Mode::empty(),ResolveFlags::NO_SYMLINKS|ResolveFlags::NO_MAGICLINKS)?;
 let f=fs::File::from(fd);let m=f.metadata()?;
 if !m.is_file()||m.uid()!=process::getuid().as_raw()||m.mode()&0o777!=0o600||m.len()>limit{bail!("небезопасный файл индекса")}
 Ok(f)
}
fn private_base(create:bool)->Result<PathBuf>{
 let p=state_dir().join("search-index");
 if create&&!p.exists(){
  // Refuse symlink parents, including an unexpectedly redirected state root.
  let state=state_dir();
  if !state.exists(){
   let parent=nofollow_dir(state.parent().context("нет каталога состояния")?)?;
   let name=state.file_name().context("нет имени каталога состояния")?;
   match rfs::mkdirat(&parent,name,Mode::from_raw_mode(0o700)){Ok(())=>{},Err(rustix::io::Errno::EXIST)=>{},Err(e)=>return Err(e.into())}
  }
  nofollow_dir(&state)?;
  match fs::DirBuilder::new().mode(0o700).create(&p){Ok(())=>{},Err(e) if e.kind()==std::io::ErrorKind::AlreadyExists=>{},Err(e)=>return Err(e.into())}
 }
 own_dir(&p)?;
 if p.as_os_str().as_encoded_bytes().contains(&b':'){bail!("двоеточие в пути каталога private index не поддерживается")}
 Ok(p)
}
fn lock(base:&Path)->Result<OwnedFd>{
 let parent=own_dir(base)?;
 let f=rfs::openat(&parent,"refresh.lock",OFlags::CREATE|OFlags::RDWR|OFlags::NOFOLLOW|OFlags::CLOEXEC,Mode::from_raw_mode(0o600))?;
 let m=rfs::fstat(&f)?;
 if m.st_uid!=process::getuid().as_raw()||m.st_mode&0o177777!=0o100600{bail!("небезопасный файл блокировки индекса")}
 rfs::flock(&f,FlockOperation::NonBlockingLockExclusive).context("индекс уже обновляется")?;
 Ok(f)
}
fn key(p:&Path)->String{blake3::hash(p.as_os_str().as_encoded_bytes()).to_hex().to_string()}
fn validate_scope(p:&Path,roots:&[RootDir])->Result<OwnedFd>{
 if !p.is_absolute()||p==Path::new("/")||p.starts_with(state_dir())||
  ["/proc","/sys","/dev","/run"].iter().any(|r|p.starts_with(r))||p.to_str().is_none()||
  p.components().any(|c|matches!(c,std::path::Component::ParentDir|std::path::Component::CurDir)){bail!("выберите абсолютную обычную папку (не системный корень и не состояние Полки)")}
 let fd=nofollow_dir(p)?;
 // No symbolic components (including the configured share's own path).
 if !roots.iter().any(|r|p.starts_with(&r.path)&&nofollow_dir(&r.path).is_ok()){bail!("папка не входит в открытые общие папки Полки")}
 if p.canonicalize()?!=p{bail!("не канонический путь папки индекса")}
 Ok(fd)
}
fn roots(cfg:&Config)->Vec<RootDir>{cfg.folders.iter().map(|f|RootDir{id:f.id.clone(),name:f.name.clone(),path:f.path.clone()}).collect()}
fn read_scope(dir:&Path)->Result<PathBuf>{
 own_dir(dir)?;
 let f=own_file(&dir.join("scope"),8192)?;let mut s=String::new();f.take(8193).read_to_string(&mut s)?;
 if s.len()>8192||s.contains('\0'){bail!("неверная запись индекса")}
 let p=PathBuf::from(s);if dir.file_name().and_then(|n|n.to_str())!=Some(key(&p).as_str()){bail!("неверный идентификатор индекса")}
 Ok(p)
}
fn registered(base:&Path)->Vec<(PathBuf,PathBuf)>{
 let Ok(d)=fs::read_dir(base)else{return vec![]};
 let mut dirs:Vec<_>=d.flatten().filter(|e|e.file_name().to_str().is_some_and(|n|n.len()==64&&n.bytes().all(|b|b.is_ascii_hexdigit()))).map(|e|e.path()).collect();
 dirs.sort();dirs.into_iter().take(128).filter_map(|d|read_scope(&d).ok().map(|p|(d,p))).take(MAX_SCOPES).collect()
}
fn refresh_locked(base:&Path,scope:&Path,allowed:&[RootDir],register:bool,recheck:impl FnOnce()->Result<Vec<RootDir>>)->Result<u64>{
 let pinned=validate_scope(scope,allowed)?;
 let dir=base.join(key(scope));
 if register&&fs::symlink_metadata(dir.join("scope")).is_err()&&registered(base).len()>=MAX_SCOPES{bail!("достигнут предел зарегистрированных областей")}
 if dir.exists(){
  own_dir(&dir)?;
  if fs::symlink_metadata(dir.join("scope")).is_ok()&&read_scope(&dir)?!=scope{bail!("идентификатор индекса не совпал")}
 }else{
  if !register||registered(base).len()>=MAX_SCOPES{bail!("достигнут предел зарегистрированных областей")}
  fs::DirBuilder::new().mode(0o700).create(&dir)?;
 }
 // The output is entirely private until successful completion and validation.
 // updatedb resolves /proc/PID/fd/N to the real scope (not proc paths).
 let stage=tempfile::Builder::new().prefix(".build-").tempdir_in(&dir)?;
 let db=stage.path().join("index.db");
 let mut cmd=Command::new("timeout");
 cmd.args(["--kill-after=3s","120s","updatedb","-U"]).arg(fd_path(&pinned))
   .arg("-o").arg(&db).args(["-l","no","--prune-bind-mounts","no","--add-prunenames",PRUNE,"--add-single-prunepath"]).arg(state_dir())
   .stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null());
 unsafe{cmd.pre_exec(||{
   let current=process::getrlimit(Resource::Fsize);
   let cap=current.maximum.map_or(MAX_DB,|v|v.min(MAX_DB));
   process::setrlimit(Resource::Fsize,Rlimit{current:Some(cap),maximum:Some(cap)}).map_err(std::io::Error::from)?;
   Ok(())
 });}
 let status=cmd.status().context("не удалось запустить updatedb (установите plocate)")?;
 if !status.success(){bail!("updatedb не завершился (код {:?}); прежний индекс сохранён",status.code())}
 // Shares may have changed while the index was built. Do not publish under
 // a different root/symlink or a now-revoked share.
 let now=validate_scope(scope,&recheck()?)?;
 let a=rfs::fstat(&pinned)?;let b=rfs::fstat(&now)?;
 if (a.st_dev,a.st_ino)!=(b.st_dev,b.st_ino){bail!("корень индекса изменился, прежний индекс сохранён")}
 let fd=rfs::openat2(CWD,&db,OFlags::RDONLY|OFlags::NONBLOCK|OFlags::CLOEXEC,Mode::empty(),ResolveFlags::NO_SYMLINKS|ResolveFlags::NO_MAGICLINKS)?;
 let product=fs::File::from(fd);let m=product.metadata()?;
 if !m.is_file()||m.uid()!=process::getuid().as_raw()||m.len()==0||m.len()>MAX_DB{bail!("неверный размер/владелец индекса")}
 product.set_permissions(fs::Permissions::from_mode(0o600))?;product.sync_all()?;
 // Private directory verified, old DB untouched until atomic replace.
 own_dir(&dir)?;
 fs::rename(&db,dir.join("index.db"))?;
 if fs::symlink_metadata(dir.join("scope")).is_err(){
  let mut record=tempfile::NamedTempFile::new_in(&dir)?;
  record.as_file().set_permissions(fs::Permissions::from_mode(0o600))?;
  record.write_all(scope.as_os_str().as_encoded_bytes())?;record.as_file().sync_all()?;
  record.persist_noclobber(dir.join("scope"))?;
 }
 fs::File::from(own_dir(&dir)?).sync_all()?;
 Ok(m.len())
}
pub fn register(scope:&Path,cfg:&Config)->Result<u64>{
 // Do not canonicalize away symlinks: the provided path itself must be safe.
 let allowed=roots(cfg);validate_scope(scope,&allowed)?;
 let base=private_base(true)?;let _guard=lock(&base)?;
 refresh_locked(&base,scope,&allowed,true,||Ok(roots(&Config::load()?)))
}
pub fn refresh_due(cfg:&Config){
 let Ok(base)=private_base(false)else{return};
 let Ok(_guard)=lock(&base)else{return};let allowed=roots(cfg);
 for (dir,scope) in registered(&base){
  if validate_scope(&scope,&allowed).is_err(){continue}
  let recent=own_file(&dir.join("index.db"),MAX_DB).ok().and_then(|f|f.metadata().ok()).and_then(|m|m.modified().ok()).is_some_and(|t|SystemTime::now().duration_since(t).is_ok_and(|a|a<REFRESH));
  if !recent{match refresh_locked(&base,&scope,&allowed,false,||Ok(roots(&Config::load()?))){Ok(n)=>println!("Поиск: private index обновлён ({n} байт)"),Err(e)=>eprintln!("Поиск: индекс не обновлён: {e}")}}
 }
}
// Query only approved, intersecting scopes; the caller also independently
// confines and opens every hit. A revoked scope is never used.
pub fn databases(base:&Path,roots:&[RootDir])->Vec<PathBuf>{
 let Ok(dir)=private_base(false)else{return vec![]};
 registered(&dir).into_iter().filter_map(|(d,p)|{
  if !(p.starts_with(base)||base.starts_with(&p))||validate_scope(&p,roots).is_err(){return None}
  let db=d.join("index.db");own_file(&db,MAX_DB).ok()?;Some(db)
 }).collect()
}


#[cfg(test)]mod tests{
 use super::*;
 #[test]fn private_scope_index_and_revocation(){
  // The fixture uses only its private temp tree, never the real Polka state.
  if Command::new("updatedb").arg("--version").stdout(Stdio::null()).stderr(Stdio::null()).status().is_err(){return}
  let t=tempfile::tempdir().unwrap();let root=t.path().join("scope");let base=t.path().join("index");
  fs::create_dir(&root).unwrap();fs::DirBuilder::new().mode(0o700).create(&base).unwrap();
  let root=root.canonicalize().unwrap();let base=base.canonicalize().unwrap();
  fs::create_dir(root.join("folder")).unwrap();fs::write(root.join("folder/fixture-needle.svg"),b"x").unwrap();
  fs::create_dir(root.join("node_modules")).unwrap();fs::write(root.join("node_modules/fixture-needle.svg"),b"x").unwrap();
  let allowed=vec![RootDir{id:"r".into(),name:"scope".into(),path:root.clone()}];
  let n=refresh_locked(&base,&root,&allowed,true,||Ok(allowed.clone())).unwrap();assert!(n>0);
  let dir=base.join(key(&root));let db=dir.join("index.db");
  let old=fs::read(&db).unwrap();
  assert_eq!(own_file(&db,MAX_DB).unwrap().metadata().unwrap().mode()&0o777,0o600);
  assert_eq!(registered(&base).len(),1);
  let out=Command::new("plocate").args(["-0","-d"]).arg(&db).arg("fixture-needle").output().unwrap();
  assert!(out.status.success());assert_eq!(out.stdout.split(|b|*b==0).filter(|b|!b.is_empty()).collect::<Vec<_>>(),vec![root.join("folder/fixture-needle.svg").as_os_str().as_encoded_bytes()]);
  assert!(validate_scope(&root,&[]).is_err());
  std::os::unix::fs::symlink(&root,t.path().join("link")).unwrap();assert!(validate_scope(&t.path().join("link"),&allowed).is_err());
  // Refuse publication if share is removed during build; old DB stays exact.
  assert!(refresh_locked(&base,&root,&allowed,false,||Ok(vec![])).is_err());assert_eq!(fs::read(&db).unwrap(),old);
 }
}
