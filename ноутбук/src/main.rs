//! Полка: папки ноутбука на телефоне.
mod backup; mod catalog; mod semantic; mod search_index; mod provenance; mod reverse; mod api; mod config; mod haul; mod places; mod proto; mod shelf; mod thumbs; mod tls;

use anyhow::{Context, Result, bail};
use config::{Config, Devices, Invite};
use hyper_util::{rt::{TokioExecutor, TokioIo, TokioTimer}, server::conn::auto::Builder, service::TowerToHyperService};
use std::{net::{Ipv4Addr, SocketAddr}, path::PathBuf, sync::{Arc, RwLock}, time::Duration};
use tokio::net::TcpListener;

#[global_allocator]
static ALLOC: mimalloc::MiMalloc = mimalloc::MiMalloc;

const HELP: &str = "polka — папки ноутбука на телефоне

  polka backup|restore|snapshot ИСТОЧНИК ПАПКА
  polka verify ПАПКА_КОПИИ
  polka открыть / Ноутбук     показать весь ноутбук, в порядке боковой панели «Файлов»
  polka открыть ПАПКА [ИМЯ]   показать только эту папку
  polka закрыть ПАПКА         убрать папку с телефона (сами файлы остаются)
  polka папки                 что открыто
  polka смысл ROOT INDEX BINARY SOCKET sha256:MODEL [BUILD_RECEIPT_JSON]
  polka смысл lazy RUNTIME MODEL  запускать закреплённую модель только по запросу
  polka смысл external        вернуть внешний приватный сокет
  polka смысл выключить       отключить смысловой поиск (индекс остаётся)
  polka индекс ПАПКА          создать/обновить частный индекс открытой папки
  polka телефон               познакомить новый телефон: QR-код на две минуты
  polka телефон --adb         то же, но приглашение уходит на подключённый по adb телефон
  polka телефоны              какие телефоны знакомы
  polka забыть ИМЯ            закрыть доступ телефону
  polka служба                работать (это запускает systemd)";

fn main() -> Result<()> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let arg = |i: usize| args.get(i).map(String::as_str);
    match arg(0) {
        Some(op @ ("backup" | "restore" | "verify" | "snapshot")) => {
            let source = std::path::Path::new(arg(1).context("Выберите источник")?);
            println!("{}", backup::run(op,source,arg(2).map(std::path::Path::new))?);
            Ok(())
        }
        Some("служба") => tokio::runtime::Builder::new_multi_thread().worker_threads(4).enable_all().build()?.block_on(serve()),
        Some("открыть") => {
            let mut c = Config::load()?;
            c.add(&PathBuf::from(arg(1).context("какую папку?")?), arg(2).map(str::to_owned))?;
            println!("Открыта: {}", c.folders.last().unwrap().path.display());
            reload()
        }
        Some("закрыть") => {
            let mut c = Config::load()?;
            let p = PathBuf::from(arg(1).context("какую папку?")?);
            let p = p.canonicalize().unwrap_or(p);
            let n = c.folders.len();
            c.folders.retain(|f| f.path != p);
            if c.folders.len() == n { bail!("эта папка и не была открыта") }
            c.save()?;
            reload()
        }
        Some("смысл") => {
            match(arg(1),args.len()){
                (Some("выключить"),2)=>{semantic::disable()?;println!("Смысловой поиск выключен");},
                (Some("lazy"),4)=>{semantic::configure_lazy(std::path::Path::new(arg(2).unwrap()),std::path::Path::new(arg(3).unwrap()))?;println!("Lazy runtime настроен; модель запускается только при запросе, выключается после 90 секунд простоя.");},
                (Some("external"),2)=>{semantic::external()?;println!("Используется внешний приватный Unix-сокет.");},
                _=>{semantic::configure(&args[1..],&Config::load()?)?;println!("Смысловой поиск настроен; нужен запущенный владельцем приватный Unix-сокет.");}
            } Ok(())
        }
        Some("индекс") => { let c=Config::load()?; let p=PathBuf::from(arg(1).context("какую открытую папку индексировать?")?); let n=search_index::register(&p,&c)?; println!("Частный индекс: {} · {} байт",p.display(),n); Ok(()) }
        Some("папки") => { for f in Config::load()?.folders { println!("{}  {}", f.name, f.path.display()) } Ok(()) }
        Some("телефоны") => { for d in Devices::load().list { println!("{}  {}", d.name, &d.fingerprint[..16]) } Ok(()) }
        Some("забыть") => {
            let who = arg(1).context("какой телефон?")?;
            let mut d = Devices::load();
            let n = d.list.len();
            d.list.retain(|x| x.name != who && !x.fingerprint.starts_with(who));
            if d.list.len() == n { bail!("такого телефона нет") }
            d.save()?;
            reload()
        }
        Some("телефон") => invite(arg(1) == Some("--adb")),
        _ => { println!("{HELP}"); Ok(()) }
    }
}

fn reload() -> Result<()> {
    // Служба перечитает настройки; если она не запущена, прочтёт их при старте.
    let _ = std::process::Command::new("systemctl").args(["--user", "kill", "-s", "HUP", "polka.service"]).stderr(std::process::Stdio::null()).status();
    Ok(())
}

fn lan_ip() -> Result<Ipv4Addr> {
    // Пакет не уходит: ядро лишь называет адрес, с которого пошло бы наружу.
    let s = std::net::UdpSocket::bind("0.0.0.0:0")?;
    s.connect("192.0.2.1:9")?;
    match s.local_addr()?.ip() { std::net::IpAddr::V4(a) => Ok(a), _ => bail!("нет адреса в домашней сети") }
}

fn invite(adb: bool) -> Result<()> {
    let id = tls::Identity::load_or_create()?;
    let inv = Invite::create()?;
    let link = format!("polka://pair?h={}:{}&f={}&t={}", lan_ip()?, Config::load()?.port, config::short(aws_lc_rs::digest::digest(&aws_lc_rs::digest::SHA256, &id.cert).as_ref()), inv.token);
    if adb {
        let ok = std::process::Command::new("adb").args(["shell", "am", "start", "-a", "android.intent.action.VIEW", "-p", "work.maister.polka", "-d", &format!("'{link}'")])
            .stdout(std::process::Stdio::null()).status()?.success();
        if !ok { bail!("телефон по adb не ответил") }
        println!("Приглашение отправлено на телефон.");
    } else {
        let code = qrcode::QrCode::with_error_correction_level(link, qrcode::EcLevel::L)?;
        let text = code.render::<qrcode::render::unicode::Dense1x2>().quiet_zone(true).build();
        // Чёрным по белому при любой теме терминала: негатив камеры читают хуже.
        for l in text.lines() { println!("\x1b[38;2;0;0;0;48;2;255;255;255m{l}\x1b[0m") }
        println!("\nВ приложении «Полка» нажмите значок кода и наведите камеру. Код действует две минуты и один раз.");
    }
    Ok(())
}

async fn serve() -> Result<()> {
    let id = tls::Identity::load_or_create()?;
    let print = tls::fingerprint(&id.cert);
    let cfg = Config::load()?;
    let host = gethostname::gethostname().to_string_lossy().into_owned();
    let app = Arc::new(api::App {
        host: host.clone(),
        shelf: RwLock::new(Arc::new(shelf::Shelf::new(&cfg))),
        devices: RwLock::new(Devices::load()),
        thumbs: Default::default(),
        reverse: Default::default(),
        metrics: Default::default(),
    });
    let acceptor = tokio_rustls::TlsAcceptor::from(id.server_config()?);
    let listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::UNSPECIFIED, cfg.port))).await
        .with_context(|| format!("порт {} занят", cfg.port))?;
    let router = api::router(app.clone());
    // One background worker; never wait for updatedb in a search request.
    tokio::spawn(async {
        loop {
            let _ = tokio::task::spawn_blocking(|| {
                if let Ok(cfg)=Config::load(){search_index::refresh_due(&cfg)}
            }).await;
            tokio::time::sleep(search_index::REFRESH).await;
        }
    });
    reverse::start(app.clone()).await?;
    println!("Полка работает: порт {}, папок {}", cfg.port, cfg.folders.len());

    // Телефон находит ноутбук по этому объявлению, даже если роутер сменил адрес.
    let mdns = mdns_sd::ServiceDaemon::new()?;
    let info = mdns_sd::ServiceInfo::new("_polka._tcp.local.", &print[..16], &format!("polka-{}.local.", &print[..8]), "", cfg.port, &[("id", &print[..16])][..])?.enable_addr_auto();
    mdns.disable_interface(vec![mdns_sd::IfKind::LoopbackV4, mdns_sd::IfKind::LoopbackV6])?;
    mdns.register(info)?;

    let mut hup = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::hangup())?;
    let mut term = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())?;
    let mut semantic_idle=tokio::time::interval(Duration::from_secs(5));
    semantic_idle.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    loop {
        let (tcp, _) = tokio::select! {
            c = listener.accept() => match c { Ok(c) => c, Err(e) => { eprintln!("приём: {e}"); tokio::time::sleep(Duration::from_millis(200)).await; continue } },
            _ = hup.recv() => {
                match Config::load() {
                    Ok(c) => { *app.shelf.write().unwrap() = Arc::new(shelf::Shelf::new(&c)); println!("настройки перечитаны: папок {}", c.folders.len()) }
                    Err(e) => eprintln!("{e:#}"),
                }
                *app.devices.write().unwrap() = Devices::load();
                continue
            }
            _ = semantic_idle.tick() => { let shelf=app.shelf.read().unwrap().clone();semantic::reap_idle(&shelf); continue }
            _ = term.recv() => { semantic::stop_runtime();let _ = mdns.shutdown(); return Ok(()) }
            _ = tokio::signal::ctrl_c() => { semantic::stop_runtime();let _ = mdns.shutdown(); return Ok(()) }
        };
        let (acceptor, router) = (acceptor.clone(), router.clone());
        tokio::spawn(async move {
            let _ = tcp.set_nodelay(true);
            // Ноутбук уснул или телефон ушёл из сети: соединение закроется само.
            let _ = rustix::net::sockopt::set_tcp_user_timeout(&tcp, 30_000);
            let Ok(Ok(tls)) = tokio::time::timeout(Duration::from_secs(10), acceptor.accept(tcp)).await else { return };
            let Some(cert) = tls.get_ref().1.peer_certificates().and_then(|c| c.first()) else { return };
            let peer = api::Peer(tls::fingerprint(cert));
            let svc = TowerToHyperService::new(router.layer(axum::Extension(peer)));
            let mut b = Builder::new(TokioExecutor::new());
            b.http1().timer(TokioTimer::new()).max_buf_size(1 << 20);
            b.http2().timer(TokioTimer::new()).initial_stream_window_size(4 << 20).initial_connection_window_size(16 << 20)
                .max_send_buf_size(4 << 20).max_concurrent_streams(256)
                .keep_alive_interval(Duration::from_secs(20)).keep_alive_timeout(Duration::from_secs(10));
            let _ = b.serve_connection(TokioIo::new(tls), svc).await;
        });
    }
}
