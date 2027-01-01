# Releases

Small, frequent releases. Each release has a version, a short user-facing changelog, binaries, and SHA-256 sums. Keep source and compiled assets aligned with the tag. Verify the build and representative flows; mark preview releases until device testing is complete.

- Android: signed ARM64 APK, update-compatible with the previous release.
- Fedora: x86-64 RPM and archive with the host, native GTK desktop launcher and user-only installer.
- Notes: Added / Changed / Fixed, only material changes. State relevant test limitations.
- Keep private configuration, device names, keys, test files and credentials outside Git.

## Build and verification (one command, no publication)

Choose a version; update Android `versionName` and monotonically increase
`versionCode`, Fedora spec Version, README release references and the matching
`fedora/CHANGELOG-VERSION.md`. Commit changes first.

Dependencies: Fedora x86-64, Rust/Cargo, CMake, C/C++ linker/tools, Ninja,
OpenSSL, Python3/PyGObject/GTK4, RPM utilities (rpm, rpmbuild, rpm2cpio, cpio),
JDK21, Gradle9.9.4, Android SDK37.2 and Build Tools37.0.0. Set:

- `ANDROID_HOME`, `JAVA_HOME`, optionally `GRADLE_BIN` and `GRADLE_USER_HOME`.
- `POLKA_SIGNING_PROPERTIES`: owner-local signing file for existing polka.p12;
  never copy credentials into Git or staging. Do not regenerate signing keys.
- `POLKA_PROVENANCE_ENGINE`: compatible local engine checkout with provenance.py
  and bridge.py, needed for the isolated passport regression.
- `POLKA_PROVENANCE_CORE_LIB`: trusted local Provenance Core 0.4+ shared library,
  needed for the synthetic local desktop evidence audit regression. The core
  is not bundled in the Polka release.
- Optionally `RPMBUILD_BIN`, `RPMBUILD_HELPER_DIR`, `RPM_DIST` (defaults .fc45), `CARGO_OFFLINE=1`,
  `GRADLE_OFFLINE=1`, `CARGO_BUILD_JOBS`.

```sh
scripts/build-release.sh 2.9
```

The command runs Rust, synchronization, TLS and provenance regression tests,
builds a signed ARM64 APK and matching Fedora RPM/archive, checks identities,
previous Android signing certificate, neutral package ownership/time (epoch from last product/package input commit) and private
build paths, then writes SHA256SUMS. RPMs use header/payload digests (not a GPG publisher signature). Artifacts go to a new
`release-assets/VERSION/` (no overwrite).
It neither installs/restarts services nor pushes/tags/publishes GitHub releases.
The local build is not a substitute for real-device QA; keep preview status.
