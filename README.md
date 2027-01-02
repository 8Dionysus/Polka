# Polka · Полка

**Your files, between Linux and Android.**

A native file browser for accessing and organizing files on a Linux computer over Wi-Fi or a personal Tailscale network. No cloud file storage or Polka account. The phone and computer pair directly using a short-lived QR invitation.

[Хранилища, полный поиск и восстановление · руководство для рабочей ветки](STORAGE.md)

## Features

- Browse, search, open, move, copy, and transfer files; deletion moves files to the Linux trash.
- Image thumbnails, media streaming, and document previews.
- Android system file-picker integration and biometric locking.
- Local network discovery, automatic route selection, and resumable transfers.
- Mutual TLS authentication and file operations confined to the folders shared by the host.

## Android ↔ Fedora (2.12 preview)

Download the Fedora RPM or desktop archive from the [releases](https://github.com/8Dionysus/Polka/releases). For a fresh Fedora install: `sudo dnf install ./polka-2.12-1.fc45.x86_64.rpm`. For an existing per-user Polka installation, extract the desktop archive and run `./install.sh` (no sudo). The installer keeps existing Polka pairing and shares, starts the user service, and adds Polka to the application menu. On Android, open Polka, choose **Папка телефона → ноутбук**, select a folder, and optionally enable write access or background sharing. The Fedora application lists phone shares and saves selected files to Downloads/Polka. Explicitly paired folders can synchronize in both directions, preserving conflicting and previous versions rather than overwriting them silently. Deletions are not propagated. See [the sync guide](fedora/SYNC.md) for permission, conflict, and service details.

For missing desktop dependencies: `sudo dnf install python3-gobject gtk4`. See [release workflow](RELEASES.md).

## System metrics (2.5)

Android displays live hardware readings beside the host name. The optional bottom metrics chip appears only when the header is out of view (or inside folders). Tap either for icon-based details and settings; the laptop and phone have separate tabs. Live readings and the floating chip can be disabled independently. On Fedora, open the monitor icon. Sampling pauses when the respective UI is not visible. System and process metrics are distinguished; operation p50/p95/p99 are bounded to the latest 256 observations. [Common metrics contract](metrics/README.md) and [reproducible benchmark](benchmarks/README.md).

## Artifact provenance (optional)

A host may configure an absolute executable in `POLKA_PROVENANCE_BRIDGE`. The service passes only an already-authorized regular-file descriptor to the bridge. A paired Android client can inspect the available origin card for that file. The bridge and catalog are optional; no registry, personal identifiers or paths are bundled.

## Architecture

| Component | Technology |
|---|---|
| Linux host | Rust · Tokio · Axum · rustls |
| Android client | Kotlin · Jetpack Compose · OkHttp · Media3 |
| Transport | TLS · HTTP/2 · HTTP/1.1 · Protobuf · mDNS |
| Remote access | Tailscale (optional) |

`ноутбук/` contains the host service; `телефон/` contains the Android app.

## Getting started

[Download Polka 2.8 (preview)](https://github.com/8Dionysus/Polka/releases/tag/v2.8): signed Android ARM64 APK, Fedora 45 x86-64 RPM and per-user desktop archive. Write-enabled reverse sharing and two-way folder synchronization were tested with Android 35 and Fedora 45 over real TLS, including background sharing, updates and revocation. The 2.7 transport was also measured over Wi-Fi on real hardware; see the release notes. The new 2.8 flows still need physical-phone validation.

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

## Local evidence audit (Fedora, 2.9)

From the desktop window, open the document-properties button. Choose a trusted
local Provenance Core 0.4+ shared library, the canonical registry SQLite and
its actual root folder, then explicitly run the audit. These are local inputs;
the remote file share does not gain access to the registry or global counts.
Optionally rehash bounded evidence source bytes. Subject fingerprints, recorded
identity claims, component hash links and source hash results are shown
separately. None of these is proof of authorship or derivation.

The same read-only route is available without opening a window:

```sh
polka-desktop --provenance-audit --library /trusted/libabyss_provenance_core.so \
  --db /authorized/registry.sqlite --root /authorized/studio --verify-evidence
```

The optional local library is not bundled or downloaded. The caller must choose
a trusted owner-provided library because native libraries contain executable code.
For convenience, the desktop entries can be populated with an optional
owner-created `${XDG_CONFIG_HOME:-$HOME/.config}/polka/provenance-audit.json`.
It must be a regular file owned by the local user with exact `0600` permissions,
in a user-owned directory without group/other write access. The configuration
contains only explicit local paths and a lowercase SHA-256 pin for the trusted
library:

```json
{"version":1,"library":"/trusted/libabyss_provenance_core.so","db":"/authorized/registry.sqlite","root":"/authorized/studio","library_sha256":"<64 lowercase hexadecimal characters>"}
```

The pin is checked before loading the configured library through its validated
descriptor. Changed packages need a new reviewed pin; an invalid config is
ignored without automatic fallback. Manual entry and selection remain available;
if there is no config, `POLKA_PROVENANCE_CORE_LIB`, `POLKA_PROVENANCE_DB`
and `POLKA_PROVENANCE_ROOT` can pre-fill the manual inputs. An explicit manual
library is an owner trust choice; the CLI accepts `--library-sha256` to pin it.
Polka never creates or edits this config. No audit runs until requested. The report contains only aggregate counters,
never raw paths, hashes or artifact content; the application does not upload
or save it. Counts are local corpus information, not a public report.

[Download Polka 2.12 (preview)](https://github.com/8Dionysus/Polka/releases/tag/v2.12): explicit metadata-only semantic candidates, separate from lexical search. Requires an owner-configured private index and local runtime; no network model or provenance attestation.

Current source: **2.12 preview**. The project is under active development.


### Optional fast private search index (Fedora 2.11)

`polka индекс /absolute/already-shared/folder` explicitly creates or refreshes
a lexical search index for that existing share subtree (up to eight scopes;
not the filesystem root). Install Fedora's `plocate` package if using the
standalone archive. Indexes are under `$XDG_STATE_HOME/polka/search-index`
(or `~/.local/state/polka/search-index`), privately owned (0700 directories,
0600 database/registration). No system database or group permissions change;
service retains NoNewPrivileges. Registered scopes refresh sequentially in
the service, at most around every 30 minutes, never on the search request path.
Each update is limited to 120 seconds and 256 MiB and atomically replaces the
previous index only on success. Revoked shares are skipped; no new scope is
created remotely. Build caches, VCS internals, snapshot and common backup
directory names are pruned; Polka's own state is excluded. The existing short
live traversal still supplements the index; this is lexical path/name search,
not file content or semantic search. Every candidate is reopened through the
authorized share's kernel fence, so stale, linked, or inaccessible paths
cannot become returned entries.

### Optional semantic candidates (2.12)

The ordinary name/path search is unchanged. In Android search, tap **Найти
по смыслу** to explicitly request a separate list of candidates, never
replacing lexical hits or showing artifact-content previews automatically.
The paired phone uses the existing authenticated TLS service; it cannot
change the configuration, trigger model downloads or access the model socket.
The owner can optionally allow a fixed local runtime to start on demand.

On Fedora, the owner first builds a private metadata-only index using
Abyss Provenance Core 0.6.x and configures an already shared subtree:

    polka смысл ROOT INDEX BINARY SOCKET sha256:MODEL [BUILD_RECEIPT_JSON]
    polka смысл lazy /absolute/llama-server /absolute/model.gguf
    polka смысл external
    polka смысл выключить

All paths absolute, no symlink components. Index and optional build receipt
are owner 0600 non-linked regular files in private 0700 parents. The binary
must be owner/root executable, not writable by others, and is pinned by file
identity. The socket is an owner Unix socket in a private 0700 parent;
external mode uses the runtime started/stopped by the owner, and a missing
socket reports unavailable. An explicit owner `lazy` opt-in hashes the local
GGUF against the already configured model SHA256 (up to 2 GiB), records exact
model and runtime file stamps, and runs the verified EmbeddingGemma2 arguments
with a new private Unix socket directory per launch. No service-boot launch;
the first semantic request has a 10-second health deadline. One owned child
is reused and stopped/waited after ~90 seconds idle, when configuration/share
is removed or when Polka stops. The existing systemd service handles process
group cleanup on abnormal termination. External sockets/processes are not
removed. No TCP socket or download arguments. Config is stored privately in
Polka's state directory. The optional owner-supplied semantic-build JSON
receipt is bound to the registered index fingerprint: exact index counts
are displayed only while that fingerprint matches; otherwise the coverage
count is shown as unconfirmed. Re-register after a rebuild to refresh counts.

Queries are bounded to one concurrent execution, 12 seconds plus a 1-second
kill grace, and 20 candidates from the **whole configured index**. They are
then filtered to the requested shared folder and reopened using the kernel
fence, excluding stale/unavailable entries and links. A narrower folder
therefore may show fewer or no results; this is not an exhaustive folder
ranking. The engine itself checks recorded subject fingerprints and reads
no artifact bodies. Similarity is not evidence of origin, authorship or
provenance, and Polka does not attest the model runtime from its socket.
