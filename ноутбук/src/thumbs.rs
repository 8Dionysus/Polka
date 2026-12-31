//! Миниатюры. Готовая лежит в кэше под именем, в котором зашиты путь, размер и время файла:
//! изменился файл — изменилось имя, и старая картинка не всплывёт.
use crate::{config::cache_dir, proto::Kind};
use fast_image_resize::{FilterType, ResizeAlg, ResizeOptions, Resizer, images::Image, PixelType};
use std::{fs, os::unix::fs::MetadataExt, path::{Path, PathBuf}, process::{Command, Stdio}, sync::Arc, time::Duration};
use tokio::sync::{Mutex, Semaphore};

pub struct Thumbs {
    slots: Semaphore,
    // Два одинаковых запроса не считают одно и то же дважды: второй ждёт в своей ячейке.
    lanes: Vec<Mutex<()>>,
}

impl Default for Thumbs {
    fn default() -> Self {
        let _ = fs::create_dir_all(cache_dir().join("thumbs"));
        Self { slots: Semaphore::new(6), lanes: (0..64).map(|_| Mutex::new(())).collect() }
    }
}

impl Thumbs {
    /// `source` — уже открытый файл, `/proc/self/fd/N`: повторно путь не ищем.
    pub async fn get(self: &Arc<Self>, source: PathBuf, name: &str, meta: &fs::Metadata, px: u32, metrics: &abyss_metrics::Metrics) -> Option<Vec<u8>> {
        let kind = Kind::of(name);
        if !matches!(kind, Kind::Image | Kind::Video | Kind::Audio | Kind::Pdf) { return None }
        let px = match px { 320 => 320, 0..=384 => 384, _ => 1600 };
        let key = blake3::hash(format!("2:{}:{}:{}:{}:{px}", meta.dev(), meta.ino(), meta.size(), meta.mtime_nsec() as i128 + meta.mtime() as i128 * 1_000_000_000).as_bytes());
        let hex = key.to_hex();
        let file = cache_dir().join("thumbs").join(&hex[..2]).join(&hex[2..]);
        if let Ok(b) = tokio::fs::read(&file).await { metrics.cache(true); return (!b.is_empty()).then_some(b) }
        let _lane = self.lanes[key.as_bytes()[0] as usize % 64].lock().await;
        if let Ok(b) = tokio::fs::read(&file).await { metrics.cache(true); return (!b.is_empty()).then_some(b) }
        metrics.cache(false);
        let _slot = self.slots.acquire().await.ok()?;
        let ext = name.rsplit_once('.').map(|x| x.1.to_lowercase()).unwrap_or_default();
        tokio::task::spawn_blocking(move || {
            let made = make(&source, kind, &ext, px);
            // Пустой файл — тоже ответ: картинки нет, и второй раз не пробуем.
            let _ = fs::create_dir_all(file.parent()?);
            let tmp = file.with_extension("tmp");
            if fs::write(&tmp, made.as_deref().unwrap_or_default()).is_ok() { let _ = fs::rename(tmp, file); }
            made
        }).await.ok()?
    }
}

fn make(src: &Path, kind: Kind, ext: &str, px: u32) -> Option<Vec<u8>> {
    match kind {
        Kind::Image if matches!(ext, "jpg" | "jpeg") => {
            let data = fs::read(src).ok()?;
            jpeg(&data, px).or_else(|| frame(src, px, false))
        }
        Kind::Image if matches!(ext, "heic" | "heif" | "avif") => frame(src, px, false),
        Kind::Image => {
            let r = image::ImageReader::new(std::io::BufReader::new(fs::File::open(src).ok()?)).with_guessed_format().ok()?;
            let img = r.decode().ok()?.into_rgba8();
            let (w, h) = img.dimensions();
            let mut raw = img.into_raw();
            // Прозрачное кладём на белое, как лист: иначе чёрный рисунок пропадёт на тёмной теме.
            for p in raw.chunks_exact_mut(4) {
                let a = p[3] as u32;
                for c in &mut p[..3] { *c = ((*c as u32 * a + 255 * (255 - a)) / 255) as u8 }
                p[3] = 255;
            }
            shrink(raw, w, h, px, 1)
        }
        Kind::Video => frame(src, px, true),
        Kind::Audio => frame(src, px, false),
        Kind::Pdf => {
            let fmt = if px == 320 { "-png" } else { "-jpeg" };
            let page = run(Command::new("pdftocairo").args([fmt, "-singlefile", "-f", "1", "-l", "1", "-scale-to", &px.to_string()]).arg(src).arg("-"))?;
            if px != 320 { return Some(page) }
            let img = image::load_from_memory(&page).ok()?.into_rgba8();
            compact(&img)
        }
        _ => None,
    }
}

/// JPEG раскрываем сразу уменьшенным: libjpeg умеет считать 1/2, 1/4, 1/8 прямо из коэффициентов.
fn jpeg(data: &[u8], px: u32) -> Option<Vec<u8>> {
    let mut d = turbojpeg::Decompressor::new().ok()?;
    let head = d.read_header(data).ok()?;
    let long = head.width.max(head.height);
    let scale = [turbojpeg::ScalingFactor::ONE_EIGHTH, turbojpeg::ScalingFactor::ONE_QUARTER, turbojpeg::ScalingFactor::ONE_HALF]
        .into_iter().find(|s| s.scale(long) >= px as usize).unwrap_or(turbojpeg::ScalingFactor::ONE);
    d.set_scaling_factor(scale).ok()?;
    let (w, h) = (scale.scale(head.width), scale.scale(head.height));
    let mut raw = vec![0; w * h * 4];
    d.decompress(data, turbojpeg::Image { pixels: &mut raw[..], width: w, pitch: w * 4, height: h, format: turbojpeg::PixelFormat::RGBA }).ok()?;
    let turn = exif::Reader::new().read_from_container(&mut std::io::Cursor::new(data)).ok()
        .and_then(|e| e.get_field(exif::Tag::Orientation, exif::In::PRIMARY)?.value.get_uint(0)).unwrap_or(1);
    shrink(raw, w as u32, h as u32, px, turn)
}

fn shrink(raw: Vec<u8>, w: u32, h: u32, px: u32, turn: u32) -> Option<Vec<u8>> {
    let k = (px as f64 / w.max(h) as f64).min(1.0);
    let (nw, nh) = (((w as f64 * k).round() as u32).max(1), ((h as f64 * k).round() as u32).max(1));
    let raw = if (nw, nh) == (w, h) { raw } else {
        let src = Image::from_vec_u8(w, h, raw, PixelType::U8x4).ok()?;
        let mut dst = Image::new(nw, nh, PixelType::U8x4);
        let opt = ResizeOptions::new().resize_alg(ResizeAlg::Convolution(FilterType::CatmullRom)).use_alpha(false);
        Resizer::new().resize(&src, &mut dst, &opt).ok()?;
        dst.into_vec()
    };
    let mut img = image::DynamicImage::ImageRgba8(image::RgbaImage::from_raw(nw, nh, raw)?);
    if let Some(o) = image::metadata::Orientation::from_exif(turn as u8) { img.apply_orientation(o) }
    let img = img.into_rgba8();
    if px == 320 { return compact(&img) }
    let (w, h) = (img.width() as usize, img.height() as usize);
    let mut c = turbojpeg::Compressor::new().ok()?;
    c.set_quality(if px > 384 { 88 } else { 80 }).ok()?;
    c.set_subsamp(turbojpeg::Subsamp::Sub2x2).ok()?;
    c.compress_to_vec(turbojpeg::Image { pixels: img.as_raw().as_slice(), width: w, pitch: w * 4, height: h, format: turbojpeg::PixelFormat::RGBA }).ok()
}

fn compact(img: &image::RgbaImage) -> Option<Vec<u8>> {
    webp::Encoder::from_rgba(img.as_raw(), img.width(), img.height())
        .encode_simple(false, 70.0).ok().map(|b| b.to_vec())
}

/// Кадр ролика, обложка песни или формат, который понимает только ffmpeg.
fn frame(src: &Path, px: u32, seek: bool) -> Option<Vec<u8>> {
    let shot = |at: &str| {
        let mut c = Command::new("ffmpeg");
        c.args(["-v", "error", "-nostdin", "-threads", "2"]);
        if seek { c.args(["-ss", at, "-noaccurate_seek"]); }
        c.arg("-i").arg(src).args(["-an", "-sn", "-frames:v", "1", "-vf",
            &format!("scale='min({px},iw)':'min({px},ih)':force_original_aspect_ratio=decrease")]);
        if px == 320 {
            c.args(["-c:v", "libwebp", "-quality", "70", "-f", "webp", "-"]);
        } else {
            c.args(["-q:v", "4", "-f", "mjpeg", "-"]);
        }
        run(&mut c)
    };
    // Первая секунда часто чёрная; у совсем короткого ролика третьей секунды нет.
    shot("3").or_else(|| if seek { shot("0") } else { None })
}

/// Помощник с крышкой по времени: битый файл не должен занять место навсегда.
fn run(c: &mut Command) -> Option<Vec<u8>> {
    let mut child = c.stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::null()).spawn().ok()?;
    let mut out = child.stdout.take()?;
    let reader = std::thread::spawn(move || { let mut b = Vec::new(); std::io::Read::read_to_end(&mut out, &mut b).ok().map(|_| b) });
    let end = std::time::Instant::now() + Duration::from_secs(20);
    let ok = loop {
        match child.try_wait() {
            Ok(Some(s)) => break s.success(),
            Ok(None) if std::time::Instant::now() < end => std::thread::sleep(Duration::from_millis(4)),
            _ => { let _ = child.kill(); let _ = child.wait(); break false }
        }
    };
    reader.join().ok()?.filter(|b| ok && !b.is_empty())
}
