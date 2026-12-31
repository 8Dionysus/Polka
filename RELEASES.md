# Releases

Small, frequent releases. Each release has a version, a short user-facing changelog, binaries, and SHA-256 sums. Keep source and compiled assets aligned with the tag. Verify the build and representative flows; mark preview releases until device testing is complete.

- Android: signed ARM64 APK, update-compatible with the previous release.
- Fedora: x86-64 RPM and archive with the host, native GTK desktop launcher and user-only installer.
- Notes: Added / Changed / Fixed, only material changes. State relevant test limitations.
- Keep private configuration, device names, keys, test files and credentials outside Git.
