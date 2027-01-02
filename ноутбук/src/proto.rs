//! То, что уходит на телефон. Номера полей менять нельзя: на той стороне те же номера.
#[derive(Clone, PartialEq, prost::Message)]
pub struct Entry {
    #[prost(string, tag = "1")] pub name: String,
    #[prost(enumeration = "Kind", tag = "2")] pub kind: i32,
    #[prost(uint64, tag = "3")] pub size: u64,
    #[prost(int64, tag = "4")] pub mtime: i64,
    /// Для папки: сколько в ней вещей без скрытых; u32::MAX — не успели посчитать.
    #[prost(uint32, tag = "5")] pub count: u32,
    /// Для находок поиска: адрес папки, в которой лежит.
    #[prost(string, tag = "6")] pub parent: String,
    #[prost(string, tag = "7")] pub identity: String,
    #[prost(string, tag = "8")] pub version: String,
}
#[derive(Clone, PartialEq, prost::Message)]
pub struct Listing {
    #[prost(message, repeated, tag = "1")] pub entries: Vec<Entry>,
    #[prost(uint64, tag = "2")] pub free: u64,
}
#[derive(Clone, PartialEq, prost::Message)]
pub struct SemanticListing {
    #[prost(string, tag = "1")] pub status: String,
    #[prost(string, tag = "2")] pub message: String,
    #[prost(message, repeated, tag = "3")] pub entries: Vec<Entry>,
    #[prost(string, tag = "4")] pub scope_label: String,
    #[prost(uint32, optional, tag = "5")] pub indexed: Option<u32>,
    #[prost(uint32, optional, tag = "6")] pub observations: Option<u32>,
    #[prost(uint32, tag = "7")] pub skipped_noncurrent: u32,
    #[prost(uint32, tag = "8")] pub returned: u32,
    #[prost(uint32, tag = "9")] pub index_limit: u32,
}
#[derive(Clone, PartialEq, prost::Message)]
pub struct Root {
    #[prost(string, tag = "1")] pub id: String,
    #[prost(string, tag = "2")] pub name: String,
}
#[derive(Clone, PartialEq, prost::Message)]
pub struct Roots {
    #[prost(string, tag = "1")] pub host: String,
    #[prost(message, repeated, tag = "2")] pub roots: Vec<Root>,
    #[prost(message, repeated, tag = "3")] pub places: Vec<Place>,
    #[prost(bool, tag = "4")] pub hidden: bool,
    #[prost(string, tag = "5")] pub tailscale: String,
}
#[derive(Clone, PartialEq, prost::Message)]
pub struct Place {
    #[prost(string, tag = "1")] pub name: String,
    #[prost(string, tag = "2")] pub addr: String,
    #[prost(enumeration = "Role", tag = "3")] pub role: i32,
    #[prost(uint64, tag = "4")] pub free: u64,
    #[prost(uint64, tag = "5")] pub total: u64,
    #[prost(string, tag = "6")] pub path: String,
    #[prost(string, tag = "7")] pub status: String,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq, prost::Enumeration)]
#[repr(i32)]
pub enum Role { Bookmark = 0, Home = 1, Documents = 2, Music = 3, Pictures = 4, Videos = 5, Downloads = 6, Disk = 7 }
#[derive(Clone, Copy, Debug, PartialEq, Eq, prost::Enumeration)]
#[repr(i32)]
pub enum Kind {
    Other = 0, Folder = 1, Image = 2, Video = 3, Audio = 4, Pdf = 5,
    Text = 6, Document = 7, Sheet = 8, Archive = 9, App = 10, Web = 11,
}

impl Kind {
    pub fn of(name: &str) -> Kind {
        let Some((_, ext)) = name.rsplit_once('.') else { return Kind::Other };
        match ext.to_lowercase().as_str() {
            "jpg" | "jpeg" | "png" | "webp" | "gif" | "bmp" | "tif" | "tiff" | "heic" | "heif" | "avif" | "ico" => Kind::Image,
            "mp4" | "mkv" | "webm" | "mov" | "avi" | "m4v" | "ts" => Kind::Video,
            "mp3" | "flac" | "wav" | "ogg" | "opus" | "m4a" | "aac" => Kind::Audio,
            "pdf" => Kind::Pdf,
            "txt" | "md" | "json" | "yaml" | "yml" | "toml" | "csv" | "tsv" | "log" | "py" | "rs" | "sh" | "js"
            | "css" | "xml" | "ini" | "conf" | "patch" | "diff" | "sha256" | "kt" | "c" | "h" | "srt" | "svg" | "mmd" => Kind::Text,
            "doc" | "docx" | "odt" | "rtf" | "epub" | "fb2" | "ppt" | "pptx" | "odp" => Kind::Document,
            "xls" | "xlsx" | "ods" => Kind::Sheet,
            "zip" | "7z" | "rar" | "tar" | "gz" | "xz" | "zst" | "bz2" | "tgz" => Kind::Archive,
            "apk" | "deb" | "rpm" | "exe" | "msi" | "appimage" | "iso" | "flatpak" => Kind::App,
            "html" | "htm" => Kind::Web,
            _ => Kind::Other,
        }
    }
    pub fn mime(name: &str) -> &'static str {
        let ext = name.rsplit_once('.').map(|x| x.1.to_lowercase()).unwrap_or_default();
        match ext.as_str() {
            "jpg" | "jpeg" => "image/jpeg", "png" => "image/png", "webp" => "image/webp", "gif" => "image/gif",
            "mp4" | "m4v" => "video/mp4", "mkv" => "video/x-matroska", "webm" => "video/webm", "mov" => "video/quicktime",
            "mp3" => "audio/mpeg", "flac" => "audio/flac", "wav" => "audio/wav", "ogg" | "opus" => "audio/ogg", "m4a" => "audio/mp4",
            "pdf" => "application/pdf", "txt" | "md" | "log" => "text/plain; charset=utf-8", "html" | "htm" => "text/html; charset=utf-8",
            _ => "application/octet-stream",
        }
    }
}
