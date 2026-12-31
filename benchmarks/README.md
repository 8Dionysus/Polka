# Reproducible measurements

Run `python3 tests/benchmark.py path/to/polka` on a Fedora host. The script creates a new temporary 1,002-file directory, pairs a fixture certificate with an isolated service, reads 200 samples per operation over real TLS on loopback, checks SHA-256 on file transfers, and creates no user-facing share. First thumbnail is uncached; later reads are cached. These are host-loopback measurements, **not Wi-Fi or full Android UI responsiveness**. RSS is process resident memory, not peak PSS. Results vary with device and filesystem load.
