# Polka · Полка

**Your Linux files, on your Android phone.**

A native file browser for accessing and organizing files on a Linux computer over Wi-Fi or a personal Tailscale network. No cloud file storage or Polka account. The phone and computer pair directly using a short-lived QR invitation.

## Features

- Browse, search, open, move, copy, and transfer files; deletion moves files to the Linux trash.
- Image thumbnails, media streaming, and document previews.
- Android system file-picker integration and biometric locking.
- Local network discovery, automatic route selection, and resumable transfers.
- Mutual TLS authentication and file operations confined to the folders shared by the host.

## Architecture

| Component | Technology |
|---|---|
| Linux host | Rust · Tokio · Axum · rustls |
| Android client | Kotlin · Jetpack Compose · OkHttp · Media3 |
| Transport | TLS · HTTP/2 · HTTP/1.1 · Protobuf · mDNS |
| Remote access | Tailscale (optional) |

`ноутбук/` contains the host service; `телефон/` contains the Android app.

## Getting started

[Download Polka 2.3 (preview)](https://github.com/8Dionysus/Polka/releases/tag/v2.3): Android ARM64 APK and Linux x86-64 host binary (glibc 2.39+). The preview is built and signed; complete phone-to-host testing of this version is pending.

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

Current source: **2.3**. The project is under active development.
