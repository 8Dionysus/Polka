//! Настройки и память программы: какие папки открыты, какие телефоны знакомы.
use anyhow::{Context, Result, bail};
use serde::{Deserialize, Serialize};
use std::{fs, io::Write, os::unix::fs::OpenOptionsExt, path::{Path, PathBuf}};

#[derive(Serialize, Deserialize, Clone)]
pub struct Config {
    pub port: u16,
    #[serde(rename = "folder", default)]
    pub folders: Vec<Folder>,
}

#[derive(Serialize, Deserialize, Clone)]
pub struct Folder {
    pub id: String,
    pub name: String,
    pub path: PathBuf,
}

#[derive(Serialize, Deserialize, Default)]
pub struct Devices {
    #[serde(rename = "device", default)]
    pub list: Vec<Device>,
}

#[derive(Serialize, Deserialize, Clone)]
pub struct Device {
    pub name: String,
    pub fingerprint: String,
}

/// Одноразовое приглашение: живёт две минуты и сгорает при первом использовании.
#[derive(Serialize, Deserialize)]
pub struct Invite {
    pub token: String,
    pub expires: u64,
}

pub fn home() -> PathBuf {
    PathBuf::from(std::env::var_os("HOME").expect("нет переменной HOME"))
}
fn dir(var: &str, fallback: &str) -> PathBuf {
    std::env::var_os(var).map(PathBuf::from).unwrap_or_else(|| home().join(fallback)).join("polka")
}
pub fn config_file() -> PathBuf { dir("XDG_CONFIG_HOME", ".config").join("polka.toml") }
pub fn state_dir() -> PathBuf { dir("XDG_STATE_HOME", ".local/state") }
pub fn cache_dir() -> PathBuf { dir("XDG_CACHE_HOME", ".cache") }

/// Запись целиком или никак: временный файл рядом, потом переименование.
pub fn write_private(path: &Path, data: &[u8]) -> Result<()> {
    fs::create_dir_all(path.parent().unwrap())?;
    let tmp = path.with_extension("tmp");
    let mut f = fs::OpenOptions::new().create(true).write(true).truncate(true).mode(0o600).open(&tmp)?;
    f.write_all(data)?;
    f.sync_all()?;
    fs::rename(tmp, path)?;
    Ok(())
}

impl Config {
    pub fn load() -> Result<Self> {
        let path = config_file();
        if !path.exists() {
            let cfg = Config { port: 27600, folders: vec![] };
            cfg.save()?;
            return Ok(cfg);
        }
        toml::from_str(&fs::read_to_string(&path)?).with_context(|| format!("не разобрал {}", path.display()))
    }
    pub fn save(&self) -> Result<()> {
        write_private(&config_file(), toml::to_string_pretty(self)?.as_bytes())
    }
    pub fn add(&mut self, path: &Path, name: Option<String>) -> Result<()> {
        let path = path.canonicalize().with_context(|| format!("нет папки {}", path.display()))?;
        if !path.is_dir() { bail!("{} не папка", path.display()) }
        if self.folders.iter().any(|f| f.path == path) { bail!("эта папка уже открыта") }
        let name = name.unwrap_or_else(|| path.file_name().unwrap_or_default().to_string_lossy().into_owned());
        // Имя папки может смениться, а адрес на телефоне должен остаться прежним.
        let id = blake3::hash(path.as_os_str().as_encoded_bytes()).to_hex()[..8].to_string();
        self.folders.push(Folder { id, name, path });
        self.save()
    }
}

impl Devices {
    fn file() -> PathBuf { state_dir().join("devices.toml") }
    pub fn load() -> Self {
        fs::read_to_string(Self::file()).ok().and_then(|s| toml::from_str(&s).ok()).unwrap_or_default()
    }
    pub fn save(&self) -> Result<()> { write_private(&Self::file(), toml::to_string_pretty(self)?.as_bytes()) }
    pub fn knows(&self, fp: &str) -> bool { self.list.iter().any(|d| d.fingerprint == fp) }
}

pub fn now() -> u64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs()
}

impl Invite {
    fn file() -> PathBuf { state_dir().join("invite.toml") }
    pub fn create() -> Result<Self> {
        let mut raw = [0u8; 16];
        aws_lc_rs::rand::fill(&mut raw).map_err(|_| anyhow::anyhow!("нет случайных чисел"))?;
        let inv = Invite { token: short(&raw), expires: now() + 120 };
        write_private(&Self::file(), toml::to_string(&inv)?.as_bytes())?;
        Ok(inv)
    }
    /// Приглашение снимается до сравнения: на подбор есть ровно одна попытка.
    pub fn redeem(token: &str) -> bool {
        let Ok(text) = fs::read_to_string(Self::file()) else { return false };
        let _ = fs::remove_file(Self::file());
        let Ok(inv) = toml::from_str::<Invite>(&text) else { return false };
        inv.expires >= now()
            && aws_lc_rs::constant_time::verify_slices_are_equal(inv.token.as_bytes(), token.as_bytes()).is_ok()
    }
}

/// Короче запись — крупнее клетки QR-кода и быстрее его видит камера.
pub fn short(b: &[u8]) -> String { base64::Engine::encode(&base64::engine::general_purpose::URL_SAFE_NO_PAD, b) }

pub fn hex(b: &[u8]) -> String {
    use std::fmt::Write;
    b.iter().fold(String::with_capacity(b.len() * 2), |mut s, x| { let _ = write!(s, "{x:02x}"); s })
}
