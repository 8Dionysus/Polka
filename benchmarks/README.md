# Reproducible measurements

Run `python3 tests/benchmark.py path/to/polka` on a Fedora host. The script creates a new temporary 1,002-file directory, pairs a fixture certificate with an isolated service, reads 200 samples per operation over real TLS on loopback, checks SHA-256 on file transfers, and creates no user-facing share. First thumbnail is uncached; later reads are cached. These are host-loopback measurements, **not Wi-Fi or full Android UI responsiveness**. RSS is process resident memory, not peak PSS. Results vary with device and filesystem load.

## Physical Wi-Fi baseline (2.7)

[Raw results](2.7-fedora45-android-wifi.json) from a Xiaomi 13T and Fedora 45 over 802.11ax 5 GHz Wi-Fi. Isolated exact release host binary, Android Java HTTPS harness with ephemeral pinned mTLS; not the Polka UI. 1,002 synthetic files, 100 samples per operation (five warm-ups for list/search). Three 32 MiB downloads checked by SHA-256; 28.20–60.52 MB/s (median 48.28 MB/s). Negotiated Wi-Fi link 1201 Mb/s is not the measured throughput.

Reproduce with the Android SDK, JDK, OpenSSL, Python and an explicitly approved adb target:

```sh
POLKA_EXPECTED_SERIAL='<verified serial>' python3 benchmarks/wifi/run.py /path/to/polka <adb-transport-id> /path/to/android-sdk 100
```

The harness launches a temporary isolated host and transfers generated test files only. It requires an exact device serial match and cleans up its test directory. Do not run against an unauthorized phone.
