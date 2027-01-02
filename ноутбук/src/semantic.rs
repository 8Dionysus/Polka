//! Owner-configured, read-only semantic candidates from the existing Abyss
//! provenance engine. Optional owner-approved lazy local model, no artifact
//! bodies or exposed socket. No settings supplied by a remote phone.
#[path="semantic_runtime.rs"]mod runtime;
use anyhow::{Context,Result,bail};
use rustix::{fs::{self as rfs,CWD,OFlags,Mode,ResolveFlags},fd::OwnedFd,process::{self,Resource,Rlimit}};
use serde::{Serialize,Deserialize};
use std::{fs,io::{Read,Write,Seek,SeekFrom},os::unix::{fs::{DirBuilderExt,FileTypeExt,MetadataExt,PermissionsExt},process::CommandExt},path::{Path,PathBuf,Component},process::{Command,Stdio},sync::Mutex};
use crate::{config::{Config,state_dir},shelf::{Shelf,Spot,fd_path,mtime_ms},proto::{Entry,Kind,SemanticListing}};

const MAX_INDEX:u64=64*1024*1024;
const OUTPUT:u64=128*1024;
const LIMIT:usize=20;
static BUSY:Mutex<()>=Mutex::new(());
#[derive(Serialize,Deserialize,Clone,PartialEq,Eq)]
struct Stamp{dev:u64,ino:u64,size:u64,mtime:i64,mtime_ns:i64,ctime:i64,ctime_ns:i64}
impl Stamp{fn of(m:&fs::Metadata)->Self{Self{dev:m.dev(),ino:m.ino(),size:m.len(),mtime:m.mtime(),mtime_ns:m.mtime_nsec(),ctime:m.ctime(),ctime_ns:m.ctime_nsec()}}}
#[derive(Serialize,Deserialize,PartialEq,Eq)]
struct Settings{root:PathBuf,index:PathBuf,binary:PathBuf,socket:PathBuf,model_id:String,index_stamp:Stamp,binary_stamp:Stamp,indexed:Option<u32>,observations:Option<u32>,#[serde(default,skip_serializing_if="Option::is_none")]lazy:Option<runtime::Lazy>}
fn uid()->u32{process::geteuid().as_raw()}
fn open_path(p:&Path,flags:OFlags)->Result<OwnedFd>{
 if !p.is_absolute()||p.components().any(|c|matches!(c,Component::ParentDir|Component::CurDir)){bail!("требуется абсолютный путь без переходов")}
 Ok(rfs::openat2(CWD,p,flags|OFlags::CLOEXEC,Mode::empty(),ResolveFlags::NO_SYMLINKS|ResolveFlags::NO_MAGICLINKS)?)
}
fn private_dir(p:&Path)->Result<OwnedFd>{
 let fd=open_path(p,OFlags::RDONLY|OFlags::DIRECTORY)?;
 let m=rfs::fstat(&fd)?;if m.st_uid!=uid()||m.st_mode&0o7777!=0o700{bail!("каталог должен принадлежать владельцу и иметь режим 0700")}Ok(fd)
}
fn private_parent(p:&Path)->Result<OwnedFd>{private_dir(p.parent().context("нет родительской папки")?)}
fn owner_file(p:&Path,limit:u64)->Result<fs::File>{
 private_parent(p)?;
 let f=fs::File::from(open_path(p,OFlags::RDONLY|OFlags::NONBLOCK)?);let m=f.metadata()?;
 if !m.is_file()||m.uid()!=uid()||m.mode()&0o7777!=0o600||m.nlink()!=1||m.len()>limit{bail!("ожидался приватный файл 0600 без ссылок")}
 Ok(f)
}
fn binary(p:&Path)->Result<fs::File>{
 let f=fs::File::from(open_path(p,OFlags::RDONLY|OFlags::NONBLOCK)?);let m=f.metadata()?;
 if !m.is_file()||(m.uid()!=uid()&&m.uid()!=0)||m.mode()&0o6022!=0||m.mode()&0o100==0{bail!("ожидался доверенный исполняемый файл без прав записи для других")}
 Ok(f)
}
fn socket(p:&Path,required:bool)->Result<()>{
 private_parent(p)?;
 match fs::symlink_metadata(p){
  Ok(m) if m.file_type().is_socket()&&m.uid()==uid()=>Ok(()),
  Err(e) if !required&&e.kind()==std::io::ErrorKind::NotFound=>Ok(()),
  _=>bail!("приватный Unix-сокет модели недоступен")
 }
}
fn root_fd(root:&Path,shelf:&Shelf)->Result<OwnedFd>{
 if root==Path::new("/")||root.starts_with(state_dir())||!shelf.roots.iter().any(|r|root.starts_with(&r.path)&&open_path(&r.path,OFlags::PATH|OFlags::DIRECTORY).is_ok()){bail!("семантическая область должна быть явно открытой папкой")}
 open_path(root,OFlags::PATH|OFlags::DIRECTORY)
}
fn model_ok(s:&str)->bool{s.strip_prefix("sha256:").is_some_and(|x|x.len()==64&&x.bytes().all(|b|b.is_ascii_digit()||(b'a'..=b'f').contains(&b)))}
fn config_dir(create:bool)->Result<PathBuf>{
 let base=state_dir();let dir=base.join("semantic");
 if create&&!dir.exists(){
  // Existing Polka state parent only; no recursive writes through symlinks.
  open_path(&base,OFlags::RDONLY|OFlags::DIRECTORY)?;
  match fs::DirBuilder::new().mode(0o700).create(&dir){Ok(())=>{},Err(e) if e.kind()==std::io::ErrorKind::AlreadyExists=>{},Err(e)=>return Err(e.into())}
 }
 private_dir(&dir)?;Ok(dir)
}
fn read_json(p:&Path,max:u64)->Result<serde_json::Value>{
 let f=owner_file(p,max)?;let mut data=Vec::new();f.take(max+1).read_to_end(&mut data)?;
 if data.len() as u64>max{bail!("слишком большой JSON")}Ok(serde_json::from_slice(&data)?)
}
pub fn configure(args:&[String],cfg:&Config)->Result<()>{
 if !(args.len()==5||args.len()==6){bail!("polka смысл ROOT INDEX BINARY SOCKET sha256:MODEL [BUILD_RECEIPT_JSON]")}
 let root=PathBuf::from(&args[0]);let index=PathBuf::from(&args[1]);let bin=PathBuf::from(&args[2]);let sock=PathBuf::from(&args[3]);let model=&args[4];
 if !model_ok(model){bail!("укажите закреплённый sha256 модели")}
 root_fd(&root,&Shelf::new(cfg))?;
 let index_stamp=Stamp::of(&owner_file(&index,MAX_INDEX)?.metadata()?);
 let binary_stamp=Stamp::of(&binary(&bin)?.metadata()?);
 socket(&sock,false)?;
 let (indexed,observations)=if let Some(receipt)=args.get(5){
  let v=read_json(Path::new(receipt),OUTPUT)?;
  if v["scope"]!="metadata_only_semantic_candidates"||v["model_id"]!=*model||v["dimensions"]!=128||v["metric"]!="cosine"{bail!("отчёт semantic-build не совпадает с моделью/представлением")}
  let a=v["indexed_current"].as_u64().filter(|n|*n<=10_000).context("нет количества индексированных записей")?;
  let b=v["registry_observations"].as_u64().filter(|n|*n<=10_000&&*n>=a).context("нет объёма наблюдений")?;
  (Some(a as u32),Some(b as u32))
 }else{(None,None)};
 let settings=Settings{root,index,binary:bin,socket:sock,model_id:model.to_owned(),index_stamp,binary_stamp,indexed,observations,lazy:None};
 save(&settings)
}
fn save(settings:&Settings)->Result<()>{
 let dir=config_dir(true)?;let mut tmp=tempfile::NamedTempFile::new_in(&dir)?;
 tmp.as_file().set_permissions(fs::Permissions::from_mode(0o600))?;
 tmp.write_all(&serde_json::to_vec_pretty(&settings)?)?;tmp.as_file().sync_all()?;
 tmp.persist(dir.join("config.json"))?;fs::File::from(private_dir(&dir)?).sync_all()?;
 Ok(())
}
fn load()->Result<Settings>{
 let dir=config_dir(false)?;
 let cfg:Settings=serde_json::from_value(read_json(&dir.join("config.json"),OUTPUT)?)?;
 if !model_ok(&cfg.model_id)||cfg.indexed.is_some_and(|n|n>10_000)||cfg.observations.is_some_and(|n|n>10_000){bail!("неверная настройка смыслового индекса")}
 Ok(cfg)
}
pub fn configure_lazy(runtime:&Path,model:&Path)->Result<()>{
 let mut c=load()?;runtime::configure(&mut c,runtime,model)?;save(&c)
}
pub fn external()->Result<()>{
 let mut c=load()?;c.lazy=None;save(&c)
}
pub fn reap_idle(shelf:&Shelf){runtime::reap(shelf)}
pub fn stop_runtime(){runtime::stop()}
pub fn disable()->Result<()>{
 let dir=config_dir(false)?;let config=dir.join("config.json");
 owner_file(&config,OUTPUT)?;fs::remove_file(config)?;fs::File::from(private_dir(&dir)?).sync_all()?;Ok(())
}
fn result(status:&str,message:&str)->SemanticListing{SemanticListing{status:status.into(),message:message.into(),..Default::default()}}
fn relative_safe(p:&Path)->bool{
 !p.as_os_str().is_empty()&&!p.is_absolute()&&p.components().all(|c|matches!(c,Component::Normal(n) if !n.to_string_lossy().starts_with(".polka-")&&!n.to_string_lossy().chars().any(char::is_control)))
}
fn valid_result<'a>(v:&'a serde_json::Value,c:&Settings)->Result<&'a [serde_json::Value]>{
 if v["scope"]!="metadata_only_semantic_candidates"||v["model_id"]!=c.model_id||v["dimensions"]!=128||v["metric"]!="cosine"{bail!("несовместимый ответ движка")}
 let candidates=v["candidates"].as_array().context("нет кандидатов")?;
 if candidates.len()>LIMIT{bail!("превышен предел кандидатов")}Ok(candidates)
}
fn candidate(shelf:&Shelf,spot:&Spot<'_>,root:&Path,path:&str)->Option<Entry>{
 let rel=Path::new(path);if !relative_safe(rel){return None}
 let full=root.join(rel);let base=spot.real();if !full.starts_with(&base)||full.starts_with(state_dir()){return None}
 let share_relative=full.strip_prefix(&spot.root.path).ok()?;
 if !relative_safe(share_relative){return None}
 // Open only metadata through exactly the requested share's kernel fence.
 let root_fd=open_path(&spot.root.path,OFlags::PATH|OFlags::DIRECTORY).ok()?;
 let fence=if spot.root.path==Path::new("/"){ResolveFlags::IN_ROOT}else{ResolveFlags::BENEATH};
 let fd=rfs::openat2(root_fd,share_relative,OFlags::PATH|OFlags::CLOEXEC,Mode::empty(),fence|ResolveFlags::NO_SYMLINKS|ResolveFlags::NO_MAGICLINKS).ok()?;
 let meta=fs::metadata(fd_path(&fd)).ok()?;if !meta.is_file(){return None}
 let name=full.file_name()?.to_str()?.to_owned();let parent=share_relative.parent()?.to_str()?;
 let parent=if parent.is_empty(){spot.root.id.clone()}else{format!("{}/{parent}",spot.root.id)};
 // At() is the ordinary authorized address check; no untrusted host path or
 // semantic score is treated as provenance evidence.
 shelf.at(&format!("{parent}/{name}")).ok()?;
 Some(Entry{identity:crate::catalog::identity(&meta),version:crate::catalog::version(&meta),name:name.clone(),kind:Kind::of(&name) as i32,size:meta.len(),mtime:mtime_ms(&meta),count:0,parent})
}
fn call(c:&Settings,fd:&fs::File,q:&str,socket:&Path)->Result<serde_json::Value>{
 // Anonymous bounded output file; no query or response retained on disk.
 // The executable is pinned to the already inspected FD, not a swapped path.
 use std::os::fd::AsRawFd;
 let binary=PathBuf::from(format!("/proc/{}/fd/{}",std::process::id(),fd.as_raw_fd()));
 let mut output=tempfile::tempfile()?;
 let mut cmd=Command::new("timeout");
 cmd.args(["--kill-after=1s","12s"]).arg(binary).arg("semantic-find").arg(&c.index).arg(&c.root).arg(q)
   .arg("--socket").arg(socket).arg("--model-id").arg(&c.model_id).args(["--limit","20"])
   .stdin(Stdio::null()).stderr(Stdio::null()).stdout(Stdio::from(output.try_clone()?));
 unsafe{cmd.pre_exec(||{
  let cap=process::getrlimit(Resource::Fsize).maximum.map_or(OUTPUT,|x|x.min(OUTPUT));
  process::setrlimit(Resource::Fsize,Rlimit{current:Some(cap),maximum:Some(cap)}).map_err(std::io::Error::from)?;Ok(())
 });}
 if !cmd.status()?.success(){bail!("модель или смысловой индекс не ответили")}
 output.seek(SeekFrom::Start(0))?;let mut bytes=Vec::new();output.take(OUTPUT+1).read_to_end(&mut bytes)?;
 if bytes.len() as u64>OUTPUT{bail!("слишком большой ответ")}Ok(serde_json::from_slice(&bytes)?)
}
pub fn find(shelf:&Shelf,addr:&str,q:&str)->SemanticListing{
 if q.trim().is_empty()||q.len()>1024||q.chars().any(char::is_control){return result("unavailable","Введите осмысленный запрос (до 1024 байт).")}
 let Ok(_guard)=BUSY.try_lock()else{return result("busy","Другой смысловой поиск ещё выполняется.")};
 let Ok(c)=load()else{return result("unconfigured","Смысловой поиск не настроен владельцем ноутбука.")};
 let whole=shelf.roots.iter().find(|r|r.path==Path::new("/"));
 let spot=match (addr,whole){("",Some(r))=>Spot{root:r,rel:PathBuf::new()},_=>match shelf.at(addr){Ok(s)=>s,Err(_)=>return result("outside_scope","Нет доступа к этой папке.")}};
 let base=spot.real();
 if !(base.starts_with(&c.root)||c.root.starts_with(&base))||root_fd(&c.root,shelf).is_err()||spot.dir().is_err(){return result("outside_scope","Эта папка не входит в настроенный смысловой индекс.")}
 let scope=c.root.file_name().and_then(|p|p.to_str()).unwrap_or("Открытая папка").to_owned();
 let mut r=SemanticListing{status:"unavailable".into(),message:"Модель или частный индекс недоступны на ноутбуке.".into(),scope_label:scope,index_limit:LIMIT as u32,..Default::default()};
 let run=(||->Result<()>{
  let idx=owner_file(&c.index,MAX_INDEX)?;let index_stamp=Stamp::of(&idx.metadata()?);
  // Coverage receipt is tied to the exact index file at owner configuration.
  if index_stamp==c.index_stamp{r.indexed=c.indexed;r.observations=c.observations}
  let bin=binary(&c.binary)?;if Stamp::of(&bin.metadata()?)!=c.binary_stamp{bail!("изменился файл движка")}
  let pinned=root_fd(&c.root,shelf)?;let before=rfs::fstat(&pinned)?;
  let socket=runtime::socket_for(&c).map_err(|e|{
   r.message=if c.lazy.is_some(){eprintln!("Смысловой runtime: {e}");"Локальная модель не запустилась или закреплённый файл изменился. Проверьте настройку на ноутбуке.".into()}else{"Приватный Unix-сокет модели недоступен. Запустите локальную модель на ноутбуке.".into()};
   e
  })?;
  let response=call(&c,&bin,q,&socket);
  // Touch the last-used timestamp even after a failed bounded query; stamp
  // mismatch aborts the response rather than accepting a swapped model.
  runtime::finish(&c)?;
  let v=response?;let items=valid_result(&v,&c)?;
  let root_now=root_fd(&c.root,shelf)?;let after=rfs::fstat(&root_now)?;
  if Stamp::of(&owner_file(&c.index,MAX_INDEX)?.metadata()?)!=index_stamp{
   r.indexed=None;r.observations=None;bail!("индекс изменился во время поиска")
  }
  if (before.st_dev,before.st_ino)!=(after.st_dev,after.st_ino)||load()?!=c{bail!("настройка или корень изменились во время поиска")}
  r.skipped_noncurrent=v["skipped_noncurrent"].as_u64().and_then(|n|u32::try_from(n).ok()).filter(|n|*n<=10_000).context("неверный счётчик актуальности")?;
  r.returned=items.len() as u32;
  let mut seen=std::collections::HashSet::new();
  for item in items{
   if item["scope"]!="semantic_candidate_not_provenance_proof"||!item["score"].as_f64().is_some_and(|s|s.is_finite()&&(-1.0..=1.0).contains(&s)){continue}
   if let Some(p)=item["path"].as_str().filter(|p|seen.insert(*p)){if let Some(e)=candidate(shelf,&spot,&c.root,p){r.entries.push(e)}}
  }
  r.status="ok".into();r.message="Кандидаты по метаданным, не по содержимому и не доказательство происхождения.".into();Ok(())
 })();
 if run.is_err(){r.entries.clear();r.returned=0}
 r
}


#[cfg(test)]mod tests{
 use super::*;
 use crate::shelf::RootDir;
 #[test]fn candidates_are_metadata_only_and_confined(){
  let t=tempfile::tempdir().unwrap();let root=t.path().join("share");fs::create_dir(&root).unwrap();
  fs::create_dir(root.join("inside")).unwrap();fs::write(root.join("inside/file.txt"),b"not read").unwrap();
  fs::write(t.path().join("outside.txt"),b"outside").unwrap();
  std::os::unix::fs::symlink(t.path(),root.join("escape")).unwrap();
  let shelf=Shelf{roots:vec![RootDir{id:"r".into(),name:"fixture".into(),path:root.clone()}]};
  let spot=shelf.at("r/inside").unwrap();
  let e=candidate(&shelf,&spot,&root,"inside/file.txt").unwrap();assert_eq!(e.parent,"r/inside");assert_eq!(e.size,8);
  assert!(candidate(&shelf,&spot,&root,"escape/outside.txt").is_none());
  assert!(candidate(&shelf,&shelf.at("r").unwrap(),&root,"escape/outside.txt").is_none());
  assert!(candidate(&shelf,&spot,&root,"inside/../escape/outside.txt").is_none());
  fs::remove_file(root.join("inside/file.txt")).unwrap();assert!(candidate(&shelf,&spot,&root,"inside/file.txt").is_none());
  let model=format!("sha256:{}","1".repeat(64));
  let fixture=serde_json::json!({"scope":"metadata_only_semantic_candidates","model_id":model,"dimensions":128,"metric":"cosine","skipped_noncurrent":0,"candidates":[]});
  let script=t.path().join("fake-core");fs::write(&script,format!("#!/bin/sh\nprintf '%s' '{}'\n",fixture)).unwrap();
  fs::set_permissions(&script,fs::Permissions::from_mode(0o700)).unwrap();
  let f=binary(&script).unwrap();let stamp=Stamp::of(&f.metadata().unwrap());
  let cfg=Settings{root,index:t.path().join("index"),binary:script,socket:t.path().join("sock"),model_id:model,index_stamp:stamp.clone(),binary_stamp:stamp,indexed:None,observations:None,lazy:None};
  let output=call(&cfg,&f,"fixture",&cfg.socket).unwrap();assert_eq!(output,fixture);
  assert!(valid_result(&output,&cfg).unwrap().is_empty());
 }
}
