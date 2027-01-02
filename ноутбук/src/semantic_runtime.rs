//! Lazy owner-only local runtime, managed by the existing Polka service.
//! This never starts at service boot, never takes over an external socket,
//! never invokes a shell, and never kills a PID not returned by Command::spawn.
use super::*;
use std::{net::Shutdown,os::unix::net::UnixStream,process::Child,time::{Duration,Instant}};
const IDLE:Duration=Duration::from_secs(90);
const START:Duration=Duration::from_secs(10);
const MAX_MODEL:u64=2*1024*1024*1024;
static RUNNING:Mutex<Option<Running>>=Mutex::new(None);
#[derive(Serialize,Deserialize,Clone,PartialEq,Eq)]
pub(super) struct Lazy{
 runtime:PathBuf,model:PathBuf,runtime_stamp:Stamp,model_stamp:Stamp,model_id:String,
}
struct Running{
 child:Child,work:tempfile::TempDir,socket:PathBuf,setup:Lazy,parent:PathBuf,last_used:Instant,
}
impl Drop for Running{
 fn drop(&mut self){
  // Child is only our own handle. No PID files, pkill, name matching or shared
  // socket cleanup. TempDir is a unique private namespace from this launch.
  if self.child.try_wait().ok().flatten().is_none(){let _=self.child.kill();}
  let _=self.child.wait();let _=&self.work;
 }
}
fn model_file(p:&Path)->Result<fs::File>{
 let f=fs::File::from(open_path(p,OFlags::RDONLY|OFlags::NONBLOCK)?);let m=f.metadata()?;
 if !m.is_file()||(m.uid()!=uid()&&m.uid()!=0)||m.mode()&0o6022!=0||m.len()==0||m.len()>MAX_MODEL{bail!("ожидался локальный GGUF владельца до 2 ГиБ без записи для других")}
 Ok(f)
}
fn hash_model(mut f:&fs::File)->Result<(String,Stamp)>{
 use aws_lc_rs::digest::{Context,SHA256};
 let before=Stamp::of(&f.metadata()?);let mut ctx=Context::new(&SHA256);let mut buf=[0u8;64*1024];let mut bytes=0u64;
 loop{let n=f.read(&mut buf)?;if n==0{break}bytes+=n as u64;if bytes>MAX_MODEL{bail!("модель слишком велика")}ctx.update(&buf[..n]);}
 if bytes!=before.size||Stamp::of(&f.metadata()?)!=before{bail!("файл модели изменился")}
 Ok((format!("sha256:{}",crate::config::hex(ctx.finish().as_ref())),before))
}
pub(super) fn configure(c:&mut Settings,runtime:&Path,model:&Path)->Result<()>{
 let rt=binary(runtime)?;let rt_stamp=Stamp::of(&rt.metadata()?);
 let model_file=model_file(model)?;let (hash,model_stamp)=hash_model(&model_file)?;
 if hash!=c.model_id{bail!("SHA256 файла модели не совпадает с закреплённым модельным ID")}
 // Runtime was explicitly chosen by owner. Never take argv/environment
 // options from requests; the actual invocation below is fixed.
 c.lazy=Some(Lazy{runtime:runtime.into(),model:model.into(),runtime_stamp:rt_stamp,model_stamp,model_id:hash});
 Ok(())
}
fn checked(l:&Lazy,c:&Settings)->Result<()>{
 if l.model_id!=c.model_id||Stamp::of(&binary(&l.runtime)?.metadata()?)!=l.runtime_stamp||Stamp::of(&model_file(&l.model)?.metadata()?)!=l.model_stamp{
  bail!("закреплённый runtime или модель изменились; повторите настройку владельцем")
 }
 Ok(())
}
fn healthy(p:&Path)->bool{
 if socket(p,true).is_err(){return false}
 let Ok(mut stream)=UnixStream::connect(p)else{return false};
 let _=stream.set_read_timeout(Some(Duration::from_millis(250)));let _=stream.set_write_timeout(Some(Duration::from_millis(250)));
 if stream.write_all(b"GET /health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n").is_err(){return false}
 let mut status=[0u8;12];let ok=stream.read_exact(&mut status).is_ok()&&status.starts_with(b"HTTP/1.")&&status.ends_with(b" 200");
 let _=stream.shutdown(Shutdown::Both);ok
}
fn launch(c:&Settings,l:&Lazy,parent:&Path)->Result<Running>{
 checked(l,c)?;
 private_dir(parent)?;
 let work=tempfile::Builder::new().prefix(".lazy-").tempdir_in(parent)?;
 private_dir(work.path())?;
 let p=work.path().join("emb.sock");
 if p.as_os_str().as_encoded_bytes().len()>100{bail!("слишком длинный путь приватного сокета")}
 // Direct canonical executable path retains its $ORIGIN library runpath.
 // Revalidate stamps before start/after readiness and before result delivery.
 let mut cmd=Command::new(&l.runtime);
 cmd.current_dir(l.runtime.parent().context("нет каталога runtime")?)
  .arg("-m").arg(&l.model).args(["--embeddings","--pooling","mean","--host"]).arg(&p)
  .args(["--parallel","1","-c","1024","-b","512","-ub","512","-ngl","0","-t","4"])
  .stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null())
  .env("HF_HUB_OFFLINE","1").env("TRANSFORMERS_OFFLINE","1")
  .env_remove("LD_PRELOAD").env_remove("LD_LIBRARY_PATH").env_remove("LD_AUDIT")
  .env_remove("HTTP_PROXY").env_remove("HTTPS_PROXY").env_remove("ALL_PROXY")
  .env_remove("http_proxy").env_remove("https_proxy").env_remove("all_proxy");
 for (k,_) in std::env::vars_os(){if k.to_string_lossy().starts_with("LLAMA_ARG_"){cmd.env_remove(k);}}
 let child=cmd.spawn().context("не удалось запустить локальный runtime")?;
 let mut running=Running{child,work,socket:p,setup:l.clone(),parent:parent.into(),last_used:Instant::now()};
 let until=Instant::now()+START;
 while Instant::now()<until{
  if running.child.try_wait()?.is_some(){bail!("локальный runtime завершился при запуске")}
  if healthy(&running.socket){checked(l,c)?;running.last_used=Instant::now();return Ok(running)}
  std::thread::sleep(Duration::from_millis(100));
 }
 bail!("локальная модель не успела запуститься за 10 секунд")
}
pub(super) fn socket_for(c:&Settings)->Result<PathBuf>{
 let mut current=RUNNING.lock().map_err(|_|anyhow::anyhow!("runtime занят"))?;
 let Some(l)=c.lazy.as_ref()else{
  current.take();socket(&c.socket,true)?;return Ok(c.socket.clone())
 };
 let parent=c.socket.parent().context("нет приватного каталога сокета")?;
 if let Err(e)=checked(l,c){current.take();return Err(e)}
 // The external configured socket is never used or removed in lazy mode.
 // Launch in a unique temp directory, and accept only that child's socket.
 let reuse=current.as_mut().is_some_and(|r|r.setup==*l&&r.parent==parent&&r.child.try_wait().ok().is_some_and(|s|s.is_none())&&socket(&r.socket,true).is_ok());
 if !reuse{current.take();*current=Some(launch(c,l,parent)?);}
 Ok(current.as_ref().unwrap().socket.clone())
}
pub(super) fn finish(c:&Settings)->Result<()>{
 if let Some(l)=c.lazy.as_ref(){
  let checked=checked(l,c);
  if let Ok(mut current)=RUNNING.lock(){if checked.is_err(){current.take();}else if let Some(r)=current.as_mut(){r.last_used=Instant::now();}}
  checked?;
 }
 Ok(())
}
// Called from the ordinary service loop. Never unload during a query.
pub(super) fn reap(shelf:&Shelf){
 let Ok(_busy)=BUSY.try_lock()else{return};
 let Ok(mut slot)=RUNNING.try_lock()else{return};
 if let Some(r)=slot.as_mut(){
  let configured=load().ok().is_some_and(|c|c.lazy.as_ref()==Some(&r.setup)&&c.socket.parent()==Some(r.parent.as_path())&&root_fd(&c.root,shelf).is_ok()&&checked(&r.setup,&c).is_ok());
  if !configured||r.last_used.elapsed()>=IDLE||r.child.try_wait().ok().flatten().is_some(){slot.take();}
 }
}
pub(super) fn stop(){
 if let Ok(mut slot)=RUNNING.lock(){slot.take();}
}


#[cfg(test)]mod tests{
 use super::*;
 #[test]fn model_pin_and_owned_child_cleanup(){
  let t=tempfile::tempdir().unwrap();let model=t.path().join("fixture.gguf");fs::write(&model,b"abc").unwrap();
  let model_file=model_file(&model).unwrap();let (hash,model_stamp)=hash_model(&model_file).unwrap();
  assert_eq!(hash,"sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  // Some runners use a multicall executable behind /usr/bin/sleep.
  // Resolve only this fixture, preserving the applet name without copying an executable.
  use std::os::unix::process::CommandExt;
  let runtime=fs::canonicalize("/usr/bin/sleep").unwrap();
  let runtime_stamp=Stamp::of(&binary(&runtime).unwrap().metadata().unwrap());
  let setup=Lazy{runtime:runtime.clone(),model,runtime_stamp,model_stamp,model_id:hash};
  // Ordinary disposable process only, never the real model/runtime. Drop
  // must terminate/wait for our own handle and remove its private namespace.
  let work=tempfile::tempdir().unwrap();let path=work.path().to_owned();
  let mut child=Command::new(&runtime).arg0("sleep").arg("60").spawn().unwrap();let pid=child.id();
  assert!(child.try_wait().unwrap().is_none());
  let running=Running{child,work,socket:path.join("emb.sock"),setup,parent:t.path().into(),last_used:Instant::now()-IDLE};
  assert!(running.last_used.elapsed()>=IDLE);drop(running);
  assert!(!path.exists());assert!(!PathBuf::from(format!("/proc/{pid}")).exists());
 }
}
