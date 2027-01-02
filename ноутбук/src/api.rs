//! Что телефон может попросить.
use std::os::fd::OwnedFd;
use crate::{
    config::{Device, Devices, Invite},
    proto::{Kind, Root, Roots},
    haul::Progress,
    places,
    shelf::{Fail, Shelf, fd_path, good_name, place},
    thumbs::Thumbs,
};
use axum::{
    Router,
    body::Body,
    extract::{Extension, Query, Request, State},
    http::{HeaderMap, HeaderValue, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use bytes::{Bytes, BytesMut};
use futures_util::StreamExt;
use notify::Watcher;
use prost::Message;
use rustix::fs::{self as rfs, AtFlags, Mode, OFlags};
use serde::Deserialize;
use std::{fs, io::Write, os::unix::fs::FileExt, sync::{Arc, RwLock}, time::Duration};
use tokio::sync::mpsc;

pub struct App {
    pub host: String,
    pub shelf: RwLock<Arc<Shelf>>,
    pub devices: RwLock<Devices>,
    pub thumbs: Arc<Thumbs>,
    pub reverse: crate::reverse::Reverse,
    pub metrics: abyss_metrics::Metrics,
}
type S = State<Arc<App>>;

impl App { fn shelf(&self) -> Arc<Shelf> { self.shelf.read().unwrap().clone() } }

/// Отпечаток ключа, которым телефон подписал это соединение.
#[derive(Clone)]
pub struct Peer(pub String);

impl IntoResponse for Fail {
    fn into_response(self) -> Response { self.words().into_response() }
}
impl Fail {
    fn words(self) -> (StatusCode, String) {
        match self {
            Fail::NotFound => (StatusCode::NOT_FOUND, "Этого файла или папки уже нет".into()),
            Fail::Exists => (StatusCode::CONFLICT, "Такое имя здесь уже есть".into()),
            Fail::Denied => (StatusCode::FORBIDDEN, "Сюда доступа нет".into()),
            Fail::Full => (StatusCode::INSUFFICIENT_STORAGE, "На ноутбуке кончилось место".into()),
            Fail::OtherDisk => (StatusCode::UNPROCESSABLE_ENTITY, "Это за пределами открытой папки".into()),
            Fail::BadName => (StatusCode::BAD_REQUEST, "Такое имя не подойдёт".into()),
            Fail::IntoItself => (StatusCode::BAD_REQUEST, "Папку нельзя положить в неё саму".into()),
            Fail::Io(e) => (StatusCode::INTERNAL_SERVER_ERROR, format!("Не вышло: {e}")),
        }
    }
}

fn proto(m: &impl Message) -> Response {
    ([(header::CONTENT_TYPE, "application/x-protobuf")], m.encode_to_vec()).into_response()
}
/// Работа с диском — вне потоков, которые держат соединения.
async fn disk<T: Send + 'static>(f: impl FnOnce() -> T + Send + 'static) -> T {
    tokio::task::spawn_blocking(f).await.expect("дисковая задача упала")
}

pub fn router(app: Arc<App>) -> Router {
    Router::new()
        .route("/v1/reverse/poll", get(crate::reverse::poll))
        .route("/v1/reverse/answer", post(crate::reverse::answer))
        .route("/v1/reverse/payload", get(crate::reverse::payload))
        .route("/v1/reverse/stop", post(crate::reverse::stop))
        .route("/v1/roots", get(roots))
        .route("/v1/metrics", get(metrics))
        .route("/v1/provenance", get(provenance))
        .route("/v1/list", get(list))
        .route("/v1/find", get(find))
        .route("/v1/scan", get(scan))
        .route("/v1/inspect", get(inspect))
        .route("/v1/semantic-find", get(semantic_find))
        .route("/v1/thumb", get(thumb))
        .route("/v1/file", get(read).put(write))
        .route("/v1/op", post(op))
        .route("/v1/haul", post(haul))
        .route("/v1/watch", get(watch))
        .layer(middleware::from_fn_with_state(app.clone(), known))
        .route("/v1/pair", post(pair))
        .with_state(app)
}

async fn known(State(app): S, Extension(peer): Extension<Peer>, req: Request, next: Next) -> Response {
    if app.devices.read().unwrap().knows(&peer.0) {
        let op = match req.uri().path() { "/v1/roots"=>Some("roots"), "/v1/list"=>Some("list"), "/v1/find"=>Some("find"), "/v1/semantic-find"=>Some("semantic-find"), "/v1/thumb"=>Some("thumb"), _=>None };
        let start=std::time::Instant::now();let r=next.run(req).await;
        if let Some(op)=op.filter(|_|r.status().is_success() || r.status()==StatusCode::NOT_FOUND){app.metrics.observe(op,start.elapsed());}
        return r
    }
    (StatusCode::UNAUTHORIZED, "Этот телефон ноутбуку не знаком").into_response()
}

#[derive(Deserialize)]
struct Pair { token: String, name: String }

async fn pair(State(app): S, Extension(peer): Extension<Peer>, Query(q): Query<Pair>) -> Response {
    if !Invite::redeem(&q.token) { return (StatusCode::FORBIDDEN, "Приглашение не подошло или истекло").into_response() }
    let name: String = q.name.chars().filter(|c| !c.is_control()).take(60).collect();
    let mut d = app.devices.write().unwrap();
    d.list.retain(|x| x.fingerprint != peer.0);
    println!("знакомство: {name}");
    d.list.push(Device { name, fingerprint: peer.0 });
    match d.save() {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()).into_response(),
    }
}

async fn metrics(State(app): S) -> Response {
    let values=disk(move ||app.metrics.snapshot(&crate::config::home())).await;
    ([(header::CONTENT_TYPE,"application/json"),(header::CACHE_CONTROL,"no-store")],serde_json::to_vec(&values).unwrap()).into_response()
}

async fn roots(State(app): S) -> Response {
    let s = app.shelf();
    let roots = s.roots.iter().map(|r| Root { id: r.id.clone(), name: r.name.clone() }).collect();
    let (places, hidden, tailscale) = disk(move || (places::list(&s), places::shows_hidden(), tailscale_ip())).await;
    proto(&Roots { host: app.host.clone(), roots, places, hidden, tailscale })
}

// Только знакомому телефону. Интерфейс может появиться уже после запуска службы.
fn tailscale_ip() -> String {
    // В пользовательском режиме нет tailscale0. Адрес пишет служба перенаправления TCP.
    if let Some(path) = std::env::var_os("POLKA_TAILSCALE_FILE") {
        return fs::read_to_string(path).ok()
            .and_then(|s| s.trim().parse::<std::net::Ipv4Addr>().ok())
            .filter(|ip| matches!(ip.octets(), [100, 64..=127, _, _]))
            .map(|ip| ip.to_string()).unwrap_or_default();
    }
    if_addrs::get_if_addrs().unwrap_or_default().iter()
        .find(|i| i.name == "tailscale0" && i.ip().is_ipv4())
        .map(|i| i.ip().to_string()).unwrap_or_default()
}

#[derive(Deserialize)]
struct At { p: String, #[serde(default)] q: String, #[serde(default)] s: u32 }

async fn list(State(app): S, Query(a): Query<At>) -> Result<Response, Fail> {
    let s = app.shelf();
    Ok(proto(&disk(move || s.list(&a.p)).await?))
}
static READERS: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(3);

async fn inspect(State(app): S, Query(a): Query<At>) -> Result<Response, Fail> {
    let shelf = app.shelf();
    let permit = READERS.acquire().await.map_err(|_|Fail::Denied)?;
    let report = disk(move || {
        let _permit = permit;
        crate::catalog::inspect(&shelf, &a.p, a.s == 1)
    }).await?;
    Ok(([(header::CONTENT_TYPE, "application/json")], report.to_string()).into_response())
}

async fn scan(State(app): S, Extension(peer): Extension<Peer>, Query(a): Query<At>) -> Result<Response, Fail> {
    let permit = READERS.acquire().await.map_err(|_|Fail::Denied)?;
    let shelf = app.shelf();
    if !a.p.is_empty() { shelf.at(&a.p)?; }
    if a.q.len()>1024 || a.q.split_whitespace().count()>32 { return Err(Fail::BadName) }
    let (out, rx) = mpsc::channel::<std::io::Result<Bytes>>(32);
    tokio::task::spawn_blocking(move || {
        let _permit = permit;
        let check = || out.is_closed() || !Arc::ptr_eq(&shelf, &app.shelf())
            || !app.devices.read().unwrap().knows(&peer.0);
        crate::catalog::scan(&shelf, &a.p, &a.q, a.s == 1, check, |row| {
            out.blocking_send(Ok(format!("{row}\n").into())).is_ok()
        });
    });
    let body = Body::from_stream(futures_util::stream::unfold(rx, |mut rx| async {
        rx.recv().await.map(|x| (x,rx))
    }));
    Ok(([(header::CONTENT_TYPE, "application/x-ndjson")], body).into_response())
}

async fn find(State(app): S, Query(a): Query<At>) -> Result<Response, Fail> {
    let s = app.shelf();
    Ok(proto(&disk(move || s.find(&a.p, &a.q)).await?))
}

async fn semantic_find(State(app): S, Query(a): Query<At>) -> Response {
    let s=app.shelf();
    let previous=app.clone();
    let response=disk(move || {
        let result=crate::semantic::find(&s,&a.p,&a.q);
        // If authorized shares were reloaded mid-query, discard the result.
        if !Arc::ptr_eq(&s,&previous.shelf()){return crate::proto::SemanticListing{status:"outside_scope".into(),message:"Общие папки изменились. Повторите поиск.".into(),..Default::default()}}
        result
    }).await;
    proto(&response)
}

async fn provenance(State(app): S, Query(a): Query<At>) -> Result<Response, Fail> {
    let s = app.shelf();
    // Same authorized shelf opening as ordinary file access; never accept host paths.
    let fd = disk(move || -> Result<_, Fail> {
        let fd=s.at(&a.p)?.open(OFlags::RDONLY | OFlags::NONBLOCK)?;
        if !fs::metadata(fd_path(&fd))?.is_file() { return Err(Fail::NotFound) }
        Ok(fd)
    }).await?;
    Ok(crate::provenance::observe(fd).await)
}

async fn thumb(State(app): S, Query(a): Query<At>) -> Result<Response, Fail> {
    let s = app.shelf();
    let name = a.p.rsplit('/').next().unwrap_or_default().to_owned();
    let (fd, meta) = disk(move || -> Result<_, Fail> {
        let fd = s.at(&a.p)?.open(OFlags::RDONLY | OFlags::NONBLOCK)?;
        let meta = fs::metadata(fd_path(&fd))?;
        Ok((fd, meta))
    }).await?;
    let mime = if a.s == 320 { "image/webp" } else { "image/jpeg" };
    let preview = app.thumbs.get(fd_path(&fd), &name, &meta, a.s, &app.metrics).await;
    drop(fd);
    Ok(match preview {
        // Время файла стоит в самом адресе запроса, поэтому ответ не устаревает.
        Some(b) => ([(header::CONTENT_TYPE, mime), (header::CACHE_CONTROL, "private, max-age=31536000, immutable")], b).into_response(),
        None => (StatusCode::NOT_FOUND, [(header::CACHE_CONTROL, "private, max-age=86400")]).into_response(),
    })
}

/// «bytes=a-b» → [a, b). Несколько кусков сразу не поддерживаем: отдадим целиком.
fn range(h: &HeaderMap, len: u64) -> Option<Result<(u64, u64), ()>> {
    let spec = h.get(header::RANGE)?.to_str().ok()?.strip_prefix("bytes=")?;
    if spec.contains(',') { return None }
    let (a, b) = spec.split_once('-')?;
    let r = match (a.parse::<u64>().ok(), b.parse::<u64>().ok()) {
        (Some(a), Some(b)) if a <= b => (a, b.saturating_add(1).min(len)),
        (Some(a), None) if b.is_empty() => (a, len),
        (None, Some(n)) if a.is_empty() && n > 0 => (len.saturating_sub(n), len),
        _ => return None,
    };
    Some(if r.0 < r.1 { Ok(r) } else { Err(()) })
}

const CHUNK: usize = 512 * 1024;

async fn read(State(app): S, Query(a): Query<At>, headers: HeaderMap) -> Result<Response, Fail> {
    let s = app.shelf();
    let name = a.p.rsplit('/').next().unwrap_or_default().to_owned();
    let (file, meta) = disk(move || -> Result<_, Fail> {
        // NONBLOCK: чтобы именованный канал в папке не подвесил запрос.
        let f = fs::File::from(s.at(&a.p)?.open(OFlags::RDONLY | OFlags::NONBLOCK)?);
        let m = f.metadata()?;
        if !m.is_file() { return Err(Fail::NotFound) }
        let _ = rfs::fadvise(&f, 0, None, rfs::Advice::Sequential);
        Ok((f, m))
    }).await?;
    let len = meta.len();
    let tag = format!("\"{}\"", crate::catalog::version(&meta));
    let fresh = headers.get(header::IF_RANGE).is_none_or(|v| v.as_bytes() == tag.as_bytes());
    let part = if fresh { range(&headers, len) } else { None };
    let (code, from, to) = match part {
        Some(Ok((a, b))) => (StatusCode::PARTIAL_CONTENT, a, b),
        Some(Err(())) => return Ok((StatusCode::RANGE_NOT_SATISFIABLE, [(header::CONTENT_RANGE, format!("bytes */{len}"))]).into_response()),
        None => (StatusCode::OK, 0, len),
    };
    // Диск читает на три куска вперёд сети, поэтому сеть его не ждёт.
    let (tx, rx) = mpsc::channel::<std::io::Result<Bytes>>(3);
    tokio::task::spawn_blocking(move || {
        let mut at = from;
        while at < to {
            let want = CHUNK.min((to - at) as usize);
            let mut buf = BytesMut::zeroed(want);
            match file.read_at(&mut buf, at) {
                Ok(0) => { let _ = tx.blocking_send(Err(std::io::ErrorKind::UnexpectedEof.into())); return }
                Ok(n) => { buf.truncate(n); at += n as u64; if tx.blocking_send(Ok(buf.freeze())).is_err() { return } }
                Err(e) => { let _ = tx.blocking_send(Err(e)); return }
            }
        }
    });
    let body = Body::from_stream(futures_util::stream::unfold(rx, |mut rx| async { rx.recv().await.map(|x| (x, rx)) }));
    let mut r = Response::builder().status(code)
        .header(header::CONTENT_TYPE, Kind::mime(&name))
        .header(header::CONTENT_LENGTH, to - from)
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::ETAG, tag);
    if code == StatusCode::PARTIAL_CONTENT { r = r.header(header::CONTENT_RANGE, format!("bytes {from}-{}/{len}", to - 1)) }
    Ok(r.body(body).unwrap())
}

#[derive(Deserialize)]
struct Put { p: String, name: String, #[serde(default)] mtime: i64, size: Option<u64>, sha256: Option<String> }

/// Недописанный файл. Если телефон пропал посреди передачи, сервер бросает обработчик на полуслове,
/// и убрать за собой может только `Drop`.
struct Draft { dir: OwnedFd, name: String, live: bool }
impl Drop for Draft {
    fn drop(&mut self) { if self.live { let _ = rfs::unlinkat(&self.dir, &self.name, AtFlags::empty()); } }
}

/// Приём файла. До последнего байта он лежит под скрытым именем: обрыв связи не оставит в папке обрубка.
async fn write(State(app): S, Query(a): Query<Put>, body: Body) -> Result<Response, Fail> {
    good_name(&a.name)?;
    let s = app.shelf();
    let (p, t) = (a.p.clone(), format!(".polka-{:016x}", rand()));
    let (draft, file) = disk(move || -> Result<_, Fail> {
        let dir = s.at(&p)?.dir()?;
        if let Some(n) = a.size {
            let v = rfs::fstatvfs(&dir)?;
            if n > v.f_bavail * v.f_frsize { return Err(Fail::Full) }
        }
        let f = rfs::openat(&dir, &t, OFlags::WRONLY | OFlags::CREATE | OFlags::EXCL | OFlags::CLOEXEC | OFlags::NOFOLLOW, Mode::from_raw_mode(0o644))?;
        Ok((Draft { dir, name: t, live: true }, fs::File::from(f)))
    }).await?;

    let (tx, mut rx) = mpsc::channel::<Bytes>(64);
    let job = tokio::task::spawn_blocking(move || -> Result<(u64, fs::File), Fail> {
        let mut out = std::io::BufWriter::with_capacity(1 << 20, file);
        let mut n = 0;
        let mut hash = a.sha256.as_ref().map(|_| aws_lc_rs::digest::Context::new(&aws_lc_rs::digest::SHA256));
        while let Some(b) = rx.blocking_recv() {
            if let Some(h) = &mut hash { h.update(&b); }
            out.write_all(&b)?;
            n += b.len() as u64;
        }
        if let (Some(h),Some(want)) = (hash,a.sha256)
            && crate::catalog::hex(h.finish().as_ref()) != want {
            return Err(Fail::Io("SHA-256 не совпадает".into()))
        }
        Ok((n, out.into_inner().map_err(|e| Fail::Io(e.to_string()))?))
    });
    let mut whole = true;
    let mut body = body.into_data_stream();
    while let Some(b) = body.next().await {
        match b { Ok(b) => if tx.send(b).await.is_err() { break }, Err(_) => { whole = false; break } }
    }
    drop(tx);
    let got = job.await.unwrap_or_else(|e| Err(Fail::Io(e.to_string())));
    disk(move || {
        let mut draft = draft; // целиком: иначе замыкание возьмёт лишь копию флага
        let done = got.and_then(|(n, f)| {
            if !whole || a.size.is_some_and(|s| s != n) { return Err(Fail::Io("передача оборвалась".into())) }
            if a.mtime > 0 { let _ = f.set_modified(std::time::UNIX_EPOCH + Duration::from_millis(a.mtime as u64)); }
            f.sync_all()?;
            place(&draft.dir, &draft.name, &draft.dir, &a.name)
        });
        draft.live = done.is_err();
        done
    }).await.map(IntoResponse::into_response)
}

pub fn rand() -> u64 {
    let mut b = [0; 8];
    aws_lc_rs::rand::fill(&mut b).expect("нет случайных чисел");
    u64::from_ne_bytes(b)
}

#[derive(Deserialize)]
struct Op { op: String, p: String, #[serde(default)] to: String, expected: Option<String> }

impl Op {
    fn check(&self, shelf: &Shelf) -> Result<(),Fail> {
        if let Some(v) = &self.expected {
            let fd = shelf.at(&self.p)?.open(OFlags::PATH | OFlags::NOFOLLOW)?;
            let m = fs::metadata(fd_path(&fd))?;
            if crate::catalog::version(&m) != *v { return Err(Fail::Io("Объект изменился".into())) }
        }
        Ok(())
    }
}

/// Ответ — новое имя (или место в корзине): телефону оно нужно, чтобы отменить сделанное.
async fn op(State(app): S, Query(o): Query<Op>) -> Result<String, Fail> {
    let s = app.shelf();
    disk(move || { o.check(&s)?; match o.op.as_str() {
        "mkdir" => s.mkdir(&o.p, &o.to),
        "rename" => s.rename(&o.p, &o.to),
        _ => Err(Fail::NotFound),
    }}).await
}

/// Дело, которое может быть долгим. Ответ — строки: «p сделано всего», последняя «ok имя» или «no причина».
/// Телефон ушёл из сети — дело всё равно доводится до конца: брошенный на середине перенос хуже.
async fn haul(State(app): S, Query(o): Query<Op>) -> Response {
    let s = app.shelf();
    let go = Arc::new(Progress::default());
    let (out, rx) = mpsc::channel::<std::io::Result<Bytes>>(4);
    let g = go.clone();
    let mut job = tokio::task::spawn_blocking(move || { o.check(&s)?; match o.op.as_str() {
        "return" if o.expected.is_some() => s.return_move(&o.p, &o.to, &g),
        "move" => s.relocate(&o.p, &o.to, &g),
        "copy" => s.duplicate(&o.p, &o.to, &g),
        "trash" => s.trash(&o.p, &g),
        "restore" => s.restore(&o.p, &o.to, &g),
        _ => Err(Fail::NotFound),
    }});
    // Обычный случай, один диск: отвечаем сразу и обычным кодом ошибки.
    if let Ok(r) = tokio::time::timeout(Duration::from_millis(400), &mut job).await {
        return match r { Ok(Ok(n)) => format!("ok {n}\n").into_response(), Ok(Err(e)) => e.into_response(), Err(e) => Fail::Io(e.to_string()).into_response() }
    }
    tokio::spawn(async move {
        let last = loop {
            tokio::select! {
                r = &mut job => break match r { Ok(Ok(n)) => format!("ok {n}\n"), Ok(Err(e)) => format!("no {}\n", e.words().1), Err(e) => format!("no {e}\n") },
                _ = tokio::time::sleep(Duration::from_millis(200)) => {
                    use std::sync::atomic::Ordering::Relaxed;
                    let _ = out.try_send(Ok(format!("p {} {}\n", go.done.load(Relaxed), go.total.load(Relaxed)).into()));
                }
            }
        };
        let _ = out.send(Ok(last.into())).await;
    });
    Body::from_stream(futures_util::stream::unfold(rx, |mut rx| async { rx.recv().await.map(|x| (x, rx)) })).into_response()
}

/// Длинный ответ: байт «!» при каждом изменении папки и «.» раз в 15 секунд, чтобы обе стороны знали, что связь жива.
async fn watch(State(app): S, Query(a): Query<At>) -> Result<Response, Fail> {
    let s = app.shelf();
    let (tx, mut rx) = mpsc::channel::<()>(1);
    let watcher = disk(move || -> Result<_, Fail> {
        let spot = s.at(&a.p)?;
        spot.dir()?;
        let mut w = notify::recommended_watcher(move |e: notify::Result<notify::Event>| {
            if e.is_ok_and(|e| !e.kind.is_access()
                && (e.paths.is_empty() || e.paths.iter().any(|p| p.file_name().is_none_or(|n| !n.as_encoded_bytes().starts_with(b".polka-"))))) {
                let _ = tx.try_send(());
            }
        }).map_err(|e| Fail::Io(e.to_string()))?;
        w.watch(&spot.real(), notify::RecursiveMode::NonRecursive).map_err(|e| Fail::Io(e.to_string()))?;
        Ok(w)
    }).await?;
    let (out, body) = mpsc::channel::<std::io::Result<Bytes>>(2);
    tokio::spawn(async move {
        let _keep = watcher;
        if out.send(Ok(Bytes::from_static(b"."))).await.is_err() { return }
        loop {
            let beat = tokio::select! {
                e = rx.recv() => { if e.is_none() { return }
                    // Скачивание пишет в файл сотни раз в секунду; телефону хватит нескольких раз.
                    tokio::time::sleep(Duration::from_millis(80)).await; let _ = rx.try_recv(); &b"!"[..] }
                _ = tokio::time::sleep(Duration::from_secs(15)) => &b"."[..],
                _ = out.closed() => return,
            };
            if out.send(Ok(Bytes::from_static(beat))).await.is_err() { return }
            if beat == b"!" { tokio::time::sleep(Duration::from_millis(250)).await }
        }
    });
    let body = Body::from_stream(futures_util::stream::unfold(body, |mut rx| async { rx.recv().await.map(|x| (x, rx)) }));
    Ok(([(header::CACHE_CONTROL, HeaderValue::from_static("no-store"))], body).into_response())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn ranges() {
        let r = |s: &str| { let mut h = HeaderMap::new(); h.insert(header::RANGE, s.parse().unwrap()); range(&h, 100) };
        assert_eq!(r("bytes=0-9"), Some(Ok((0, 10))));
        assert_eq!(r("bytes=90-"), Some(Ok((90, 100))));
        assert_eq!(r("bytes=-10"), Some(Ok((90, 100))));
        assert_eq!(r("bytes=50-999"), Some(Ok((50, 100))));
        assert_eq!(r("bytes=100-"), Some(Err(())));
        assert_eq!(r("bytes=0-1,5-6"), None);
        assert_eq!(r("bytes=9-1"), None);
    }
}
