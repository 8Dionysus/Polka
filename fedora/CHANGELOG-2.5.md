## Added
- On-demand System Metrics panels on Android and Fedora: CPU, RAM, disk, traffic, cache and operation latency p50/p95/p99.
- Reusable bounded Rust metrics module and a versioned Android adapter.
- Reproducible benchmark: 1,002 files, 200 samples per operation on Fedora 45.

## Measured
- Folder list p50 5.3 ms; search p50 11.7 ms; cached thumbnail p50 0.37 ms.
- Linux service idle RSS 14.1 MiB.
- TLS loopback; not phone Wi-Fi. See benchmarks for full data.

## Preview
- Android 14+ / ARM64; Fedora 45 x86-64. No background telemetry or persisted history.
