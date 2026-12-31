//! Reverse sharing. Only paired phones may answer, and only the local user may request.
use crate::api::{App, Peer};
use axum::{body::Body, extract::{Extension, Query, State}, http::StatusCode, response::{IntoResponse, Response}};
use serde::{Deserialize, Serialize};
use std::{collections::HashMap, os::unix::fs::PermissionsExt, path::PathBuf, sync::{Arc, Mutex}, time::{Duration, Instant}};
use tokio::{io::{AsyncReadExt, AsyncWriteExt, AsyncSeekExt}, net::{UnixListener, UnixStream}, sync::oneshot};
use futures_util::StreamExt;

#[derive(Serialize, Deserialize, Clone)]
pub struct Job { id: String, op: String, node: String, name: String, size: u64, hash: String, expected: String }
struct Reply { ok: bool, body: Body, done: oneshot::Sender<bool> }
struct Pending { job: Job, picked: bool, tx: oneshot::Sender<Reply>, upload: Option<std::fs::File> }
struct Phone { label: String, share: String, writable: bool, seen: Instant, pending: Option<Pending> }
#[derive(Default)]
pub struct Reverse(Mutex<HashMap<String, Phone>>);
#[derive(Deserialize)]
pub struct Poll { label: String, #[serde(default)] share: String, #[serde(default)] writable: bool }
#[derive(Deserialize)]
pub struct Answer { id: String, ok: bool }
#[derive(Deserialize)]
pub struct Payload { id: String }

pub async fn poll(State(app): State<Arc<App>>, Extension(peer): Extension<Peer>, Query(q): Query<Poll>) -> Response {
    let label: String = q.label.chars().filter(|c| !c.is_control()).take(100).collect();
    {
        let mut phones = app.reverse.0.lock().unwrap();
        let p = phones.entry(peer.0.clone()).or_insert_with(|| Phone {label:label.clone(),share:q.share.clone(),writable:q.writable,seen:Instant::now(),pending:None});
        if p.share!=q.share {p.pending=None};p.share=q.share.chars().take(128).collect();p.label = label; p.writable=q.writable; p.seen = Instant::now();
    }
    for _ in 0..40 {
        {
            let mut phones = app.reverse.0.lock().unwrap();
            let Some(p) = phones.get_mut(&peer.0) else { return StatusCode::NO_CONTENT.into_response() };
            if let Some(j)=&mut p.pending {
                if !j.picked && !j.tx.is_closed() {
                    j.picked=true;
                    return ([(axum::http::header::CONTENT_TYPE,"application/json")],serde_json::to_vec(&j.job).unwrap()).into_response();
                }
            }
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    StatusCode::NO_CONTENT.into_response()
}

pub async fn answer(State(app): State<Arc<App>>, Extension(peer): Extension<Peer>, Query(q): Query<Answer>, body: Body) -> Response {
    let pending = {
        let mut phones=app.reverse.0.lock().unwrap();
        let Some(p)=phones.get_mut(&peer.0) else { return StatusCode::NOT_FOUND.into_response() };
        if !p.pending.as_ref().is_some_and(|j|j.picked && j.job.id==q.id) {return StatusCode::NOT_FOUND.into_response()}
        p.seen=Instant::now(); p.pending.take().unwrap()
    };
    let (done, rx)=oneshot::channel();
    if pending.tx.send(Reply{ok:q.ok,body,done}).is_err(){return StatusCode::GONE.into_response()}
    match rx.await {Ok(true)=>StatusCode::NO_CONTENT, _=>StatusCode::BAD_REQUEST}.into_response()
}

pub async fn payload(State(app): State<Arc<App>>, Extension(peer): Extension<Peer>, Query(q): Query<Payload>) -> Response {
    let file = {
        let mut phones=app.reverse.0.lock().unwrap();
        let Some(p)=phones.get_mut(&peer.0).filter(|p|p.writable) else {return StatusCode::NOT_FOUND.into_response()};
        let Some(j)=p.pending.as_mut().filter(|j|j.picked && j.job.id==q.id && !j.tx.is_closed()) else {return StatusCode::NOT_FOUND.into_response()};
        let Some(file)=j.upload.take() else {return StatusCode::NOT_FOUND.into_response()};
        file
    };
    let mut file=tokio::fs::File::from_std(file);
    if file.seek(std::io::SeekFrom::Start(0)).await.is_err(){return StatusCode::BAD_REQUEST.into_response()}
    let size=file.metadata().await.map(|m|m.len()).unwrap_or(0);
    let stream=futures_util::stream::try_unfold(file, |mut f|async move{
        let mut b=vec![0u8;256*1024];let n=f.read(&mut b).await?;
        if n==0 {Ok::<_,std::io::Error>(None)} else {b.truncate(n);Ok(Some((bytes::Bytes::from(b),f)))}
    });
    ([(axum::http::header::CONTENT_LENGTH,size.to_string())],Body::from_stream(stream)).into_response()
}

pub async fn stop(State(app): State<Arc<App>>, Extension(peer): Extension<Peer>) -> StatusCode {
    app.reverse.0.lock().unwrap().remove(&peer.0);
    StatusCode::NO_CONTENT
}
fn socket_path()->anyhow::Result<PathBuf>{
    let dir=std::env::var_os("XDG_RUNTIME_DIR").ok_or_else(||anyhow::anyhow!("XDG_RUNTIME_DIR missing"))?;
    Ok(PathBuf::from(dir).join("polka-reverse.sock"))
}
pub async fn start(app:Arc<App>)->anyhow::Result<()>{
    let path=socket_path()?;
    if path.exists() {
        if UnixStream::connect(&path).await.is_ok(){anyhow::bail!("Polka reverse already running")}
        std::fs::remove_file(&path)?;
    }
    let server=UnixListener::bind(&path)?;
    std::fs::set_permissions(&path,std::fs::Permissions::from_mode(0o600))?;
    tokio::spawn(async move {
        while let Ok((stream,_))=server.accept().await {
            let app=app.clone(); tokio::spawn(async move { let _=handle(app,stream).await; });
        }
    });
    Ok(())
}
#[derive(Deserialize)]
struct Local { op: String, #[serde(default)] peer:String, #[serde(default)] node:String, #[serde(default)] name:String, #[serde(default)] size:u64, #[serde(default)] hash:String, #[serde(default)] expected:String, #[serde(default)] share:String }
async fn error(s:&mut UnixStream,message:&str)->std::io::Result<()> {s.write_all(b"0").await?;s.write_all(message.as_bytes()).await}
async fn handle(app:Arc<App>,mut s:UnixStream)->anyhow::Result<()>{
    let mut request=Vec::new();
    tokio::time::timeout(Duration::from_secs(3),async{
        loop {let b=s.read_u8().await?;if b==b'\n'{break} if request.len()>=16384{return Err(std::io::Error::other("request too long"))} request.push(b);}
        Ok::<_,std::io::Error>(())
    }).await??;
    let q:Local=serde_json::from_slice(&request)?;
    if q.op=="metrics" {
        let values=tokio::task::spawn_blocking(move||app.metrics.snapshot(&crate::config::home())).await?;
        s.write_all(b"1").await?;s.write_all(&serde_json::to_vec(&values)?).await?;return Ok(())
    }
    if q.op=="devices" {
        let rows={
            let phones=app.reverse.0.lock().unwrap();
            let known=app.devices.read().unwrap();
            phones.iter().filter(|(id,p)|p.seen.elapsed()<Duration::from_secs(20)&&known.knows(id)).map(|(id,p)|serde_json::json!({"peer":id,"label":p.label,"writable":p.writable,"share":p.share,"name":known.list.iter().find(|d|d.fingerprint==**id).map(|d|d.name.as_str()).unwrap_or("Android")})).collect::<Vec<_>>()
        };
        s.write_all(b"1").await?;s.write_all(&serde_json::to_vec(&rows)?).await?;return Ok(())
    }
    if !matches!(q.op.as_str(),"list"|"file"|"hash"|"upload"|"mkdir"|"rename") || !app.devices.read().unwrap().knows(&q.peer) {error(&mut s,"Phone not available").await?;return Ok(())}
    let write=matches!(q.op.as_str(),"upload"|"mkdir"|"rename");
    if write && !app.reverse.0.lock().unwrap().get(&q.peer).is_some_and(|p|p.writable) {error(&mut s,"Read-only share").await?;return Ok(())}
    let upload=if q.op=="upload" {
        if q.size>4*1024*1024*1024 {error(&mut s,"Upload exceeds 4 GiB limit").await?;return Ok(())}
        let mut file=tokio::fs::File::from_std(tempfile::tempfile()?);
        let mut rest=q.size;let mut buf=vec![0;256*1024];
        while rest>0 {
            let cap=rest.min(buf.len() as u64) as usize;
            let n=tokio::time::timeout(Duration::from_secs(35),s.read(&mut buf[..cap])).await??;
            if n==0 {anyhow::bail!("Incomplete upload")}
            file.write_all(&buf[..n]).await?;rest-=n as u64;
        }
        file.flush().await?;file.seek(std::io::SeekFrom::Start(0)).await?;
        Some(file.into_std().await)
    } else {None};
    let (tx,rx)=oneshot::channel();
    let id=format!("{:016x}",crate::api::rand());
    let queued={
        let mut phones=app.reverse.0.lock().unwrap();
        if let Some(p)=phones.get_mut(&q.peer).filter(|p|p.seen.elapsed()<Duration::from_secs(20)&&(!write||p.writable)&&(q.share.is_empty()||q.share==p.share)){
            if p.pending.as_ref().is_some_and(|j|!j.tx.is_closed()){false}
            else {p.pending=Some(Pending{job:Job{id,op:q.op.clone(),node:q.node,name:q.name,size:q.size,hash:q.hash,expected:q.expected},picked:false,tx,upload});true}
        }else{false}
    };
    if !queued {error(&mut s,"Phone offline or busy").await?;return Ok(())}
    let Ok(Ok(reply))=tokio::time::timeout(Duration::from_secs(if q.op=="upload"{600}else if q.op=="hash"{180}else{35}),rx).await else {error(&mut s,"Phone did not answer").await?;return Ok(())};
    // First byte is success; the remaining stream terminates at EOF. No file is staged on the host.
    s.write_all(if reply.ok{b"1"}else{b"0"}).await?;
    let mut body=reply.body.into_data_stream();
    let mut count=0usize;
    let result: anyhow::Result<()> = async {
        while let Some(chunk)=tokio::time::timeout(Duration::from_secs(35),body.next()).await? {
            let chunk=chunk?; count=count.saturating_add(chunk.len());
            if (q.op!="file"||!reply.ok) && count>8*1024*1024 {anyhow::bail!("listing too large")}
            tokio::time::timeout(Duration::from_secs(35),s.write_all(&chunk)).await??;
        }
        s.shutdown().await?;Ok(())
    }.await;
    let _=reply.done.send(result.is_ok());
    result
}
