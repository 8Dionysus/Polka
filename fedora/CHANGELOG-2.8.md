## Added
- Opt-in writable phone folder and background sharing with Stop notification.
- Explicit per-pair automatic sync in a Fedora user service, with retry backoff and a Stop all control.
- Fedora ↔ Android two-way folder synchronization with saved pairs, verified SHA-256 transfers, conflict copies and previous-version preservation.
- Explicit no-clobber rename in the Fedora client.
- Optional, permission-checked artifact provenance card.

## Fixed
- Concurrent file replacement preserves the actual old version; incomplete transfers cannot publish a partial file.
- Deletions do not propagate; both sides retain independent changes.

## Verification
- Real TLS round trips, isolated Android 35 SAF/background/Stop and two-way updates; six Rust tests and nine sync regression tests.
- Background daemon: opt-in, offline retry, paired TLS transfer and disable verified.
- Provenance integration: paired TLS identity, confined file descriptor, unknown/stale record and disabled bridge checks.
- 2.7 physical Wi-Fi baseline: 1002 files, 100 samples per operation; listing p50/p95/p99 9.17/13.55/16.56 ms, search 11.62/20.05/59.94 ms, cached thumbnail 6.32/11.01/14.01 ms.
- New 2.8 flows remain preview until checked on a physical phone.
