# Polka · Полка

**Your files, between Linux and Android.**

A native file browser for accessing and organizing files on a Linux computer over Wi-Fi or a personal Tailscale network. No cloud file storage or Polka account. The phone and computer pair directly using a short-lived QR invitation.

## Features

- Browse, search, open, move, copy, and transfer files; deletion moves files to the Linux trash.
- Image thumbnails, media streaming, and document previews.
- Android system file-picker integration and biometric locking.
- Local network discovery, automatic route selection, and resumable transfers.
- Mutual TLS authentication and file operations confined to the folders shared by the host.

## Android → Fedora (2.4 preview)

Download the Fedora RPM or desktop archive from the [releases](https://github.com/8Dionysus/Polka/releases). For a fresh Fedora install: `sudo dnf install ./polka-2.7-1.fc45.x86_64.rpm`. For an existing per-user Polka installation, extract the desktop archive and run `./install.sh` (no sudo). The installer keeps existing Polka pairing and shares, starts the user service, and adds Polka to the application menu. On Android, open Polka, choose **Папка телефона → ноутбук**, select a folder, and leave the sharing dialog open. The Fedora application lists available phone shares, refreshes the folder contents automatically, and saves selected files to Downloads/Polka. No complete folder copy or direct phone listener is required. Access is read-only and ends when the share closes.

For missing desktop dependencies: `sudo dnf install python3-gobject gtk4`. See [release workflow](RELEASES.md).

## System metrics (2.5)

Android displays live hardware readings beside the host name. The optional bottom metrics chip appears only when the header is out of view (or inside folders). Tap either for icon-based details and settings; the laptop and phone have separate tabs. Live readings and the floating chip can be disabled independently. On Fedora, open the monitor icon. Sampling pauses when the respective UI is not visible. The 2.7 Android UI works with the existing 2.6 host service. System and process metrics are distinguished; operation p50/p95/p99 are bounded to the latest 256 observations. [Common metrics contract](metrics/README.md) and [reproducible benchmark](benchmarks/README.md).

## Architecture

| Component | Technology |
|---|---|
| Linux host | Rust · Tokio · Axum · rustls |
| Android client | Kotlin · Jetpack Compose · OkHttp · Media3 |
| Transport | TLS · HTTP/2 · HTTP/1.1 · Protobuf · mDNS |
| Remote access | Tailscale (optional) |

`ноутбук/` contains the host service; `телефон/` contains the Android app.

## Getting started

[Download Polka 2.7 (preview)](https://github.com/8Dionysus/Polka/releases/tag/v2.7): signed Android ARM64 APK, Fedora 45 x86-64 RPM and per-user desktop archive. Reverse sharing was tested on Android 35 and Fedora 45 using a real TLS connection, SAF folder selection, listing, exact file transfer, live refresh and revocation. Physical-phone validation remains pending.

Android 14+; Linux with a recent Rust toolchain and C/C++ build tools (including CMake). To build the host:

```sh
cd ноутбук
cargo build --release --locked
install -Dm755 target/release/polka ~/.local/bin/polka
```

Share a folder, start the host, then pair from a second terminal:

```sh
polka открыть "$HOME/Downloads" Downloads
polka служба
# In another terminal:
polka телефон
```

Make sure `~/.local/bin` is on your PATH. Scan the QR code inside Polka; the invitation expires after two minutes. The phone and host must be reachable on the same network. Prefer deliberately selected folders over sharing the whole filesystem.

For Android builds, use JDK 21, Gradle 9.9.4, Android SDK 37.2 and build tools 37.0.0:

```sh
cd телефон
gradle assembleDebug
# build/outputs/apk/debug/
```

By default builds target ARM64; use `-Pabi=x86_64` for an x86 emulator. For release builds with your own signing key, set `POLKA_SIGNING_PROPERTIES` to a local properties file containing the password for a sibling `polka.p12` keystore (alias `polka`). Do not commit signing credentials.

For remote access, connect both devices to the same private Tailscale network; optional userspace service examples are in [ноутбук/tailscale](ноутбук/tailscale). Keep Polka's normal pairing and TLS protections enabled.

Current source: **2.7 preview**. The project is under active development.
