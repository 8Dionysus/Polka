#!/usr/bin/env bash
# Build verified preview assets from a clean Polka checkout; never publish/install.
set -euo pipefail
umask 077
root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"
version="${1:?Usage: scripts/build-release.sh VERSION}"
[[ "$version" =~ ^[0-9]+\.[0-9]+(\.[0-9]+)?$ ]]
[[ "$(sed -nE 's/.*versionName = "([0-9.]+)".*/\1/p' телефон/build.gradle.kts)" == "$version" ]]
[[ "$(awk '/^Version:/ {print $2}' fedora/polka.spec)" == "$version" ]]
[[ -s "fedora/CHANGELOG-$version.md" ]]
[[ -z "$(git status --porcelain --untracked-files=normal)" ]] || { echo 'Commit source, version and changelog before release build.' >&2; exit 1; }
: "${ANDROID_HOME:?Android SDK required}"
: "${POLKA_SIGNING_PROPERTIES:?External signing properties required}"
export POLKA_SIGNING_PROPERTIES="$(realpath "$POLKA_SIGNING_PROPERTIES")"
[[ -r "$POLKA_SIGNING_PROPERTIES" && -r "$(dirname "$POLKA_SIGNING_PROPERTIES")/polka.p12" ]]
case "$POLKA_SIGNING_PROPERTIES" in "$root"/*) echo 'Signing input must be outside the checkout.' >&2; exit 1;; esac
rpmbuild="${RPMBUILD_BIN:-rpmbuild}"; command -v "$rpmbuild" >/dev/null
rpmhelper="${RPMBUILD_HELPER_DIR:-/usr/lib/rpm}"
[[ -x "$rpmhelper/check-buildroot" && -x "$rpmhelper/check-files" && -d "$rpmhelper/fileattrs" ]]
[[ "$(uname -m)" == x86_64 ]]
dist="${RPM_DIST:-.fc45}"; [[ "$dist" =~ ^\.fc[0-9]+$ ]]
# Last actual product/package input change, not a release-tool-only commit:
# avoid rebuilding native dependencies just because the release script changed.
epoch="$(git log -1 --format=%ct -- ноутбук телефон metrics fedora)"
[[ "$epoch" =~ ^[0-9]+$ ]]; export SOURCE_DATE_EPOCH="$epoch"
release="$root/release-assets/$version"; mkdir -p "$root/release-assets"
[[ ! -e "$release" ]] || { echo 'Refusing to overwrite existing verified release directory.' >&2; exit 1; }
out="$(mktemp -d "$root/release-assets/.stage-$version-XXXXXX")"
buildroot="$(mktemp -d)"
cleanup(){ rm -rf -- "$out" "$buildroot"; }
trap cleanup EXIT
# Preserve diagnostics while removing private source/build paths from Rust and native C dependencies.
sep=$'\x1f'
cargo_home="${CARGO_HOME:-$HOME/.cargo}"
export CARGO_ENCODED_RUSTFLAGS="--remap-path-prefix=$root=/src/polka${sep}--remap-path-prefix=$cargo_home=/build/cargo${sep}--remap-path-prefix=$HOME=/build/home"
export CFLAGS="${CFLAGS:-} -ffile-prefix-map=$root=/src/polka -ffile-prefix-map=$cargo_home=/build/cargo -ffile-prefix-map=$HOME=/build/home"
export CXXFLAGS="${CXXFLAGS:-} -ffile-prefix-map=$root=/src/polka -ffile-prefix-map=$cargo_home=/build/cargo -ffile-prefix-map=$HOME=/build/home"
export CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-2}"
export CARGO_TARGET_DIR="$root/ноутбук/target"
flags=(--locked); [[ "${CARGO_OFFLINE:-0}" != 1 ]] || flags+=(--offline)
(cd ноутбук; cargo test "${flags[@]}"; cargo build --release "${flags[@]}")
binary="$CARGO_TARGET_DIR/release/polka"
[[ -x "$binary" ]]
# These tests create isolated temp fixtures and TLS identities, never install the host.
python3 tests/sync_smoke.py
python3 tests/reverse_smoke.py "$binary"
python3 tests/background_sync_smoke.py "$binary"
[[ -n "${POLKA_PROVENANCE_ENGINE:-}" && -r "$POLKA_PROVENANCE_ENGINE/provenance.py" && -r "$POLKA_PROVENANCE_ENGINE/bridge.py" ]] || { echo 'A compatible local provenance engine is required for full regression.' >&2; exit 1; }
python3 tests/provenance_smoke.py "$binary" "$POLKA_PROVENANCE_ENGINE"
[[ -n "${POLKA_PROVENANCE_CORE_LIB:-}" && -r "$POLKA_PROVENANCE_CORE_LIB" ]] || { echo 'A trusted local Provenance Core 0.4+ library is required for the desktop audit regression.' >&2; exit 1; }
python3 tests/provenance_audit_smoke.py "$POLKA_PROVENANCE_CORE_LIB"

# Fedora archive and RPM derive from the same verified host binary.
fedora/package.sh "$binary" "$version" "$out" >/dev/null
bundle="$buildroot/bundle"
mkdir "$bundle"; install -m755 "$binary" fedora/polka-desktop "$bundle/"
install -m644 fedora/polka.service fedora/polka-sync.service fedora/polka.desktop fedora/polka.svg "$bundle/"
find "$bundle" -exec touch -d "@$epoch" {} +
# Package already-built binaries only; don't mutate the executable via automatic strip/postinstall.
"$rpmbuild" -bb fedora/polka.spec --define "_topdir $buildroot/rpmbuild" --define "bundle $bundle" --define "dist $dist" \
    --define "_buildhost release.local" --define "_build_id_links none" --define "__os_install_post %{nil}" \
    --define "__arch_install_post $rpmhelper/check-buildroot" --define "__check_files $rpmhelper/check-files %{buildroot}" \
    --define "_fileattrsdir $rpmhelper/fileattrs" \
    --define "source_date_epoch_from_changelog 0" --define "clamp_mtime_to_source_date_epoch 1" \
    --define "use_source_date_epoch_as_buildtime 1" --define "_binary_payload w9.zstdio"
mapfile -t rpms < <(find "$buildroot/rpmbuild/RPMS/x86_64" -name "polka-$version-1$dist.x86_64.rpm" -type f)
[[ "${#rpms[@]}" == 1 ]]
install -m644 "${rpms[0]}" "$out/"
gradle="${GRADLE_BIN:-gradle}"
gflags=(--console=plain --max-workers=2); [[ "${GRADLE_OFFLINE:-0}" != 1 ]] || gflags+=(--offline)
(cd телефон; "$gradle" "${gflags[@]}" -Pabi=arm64-v8a assembleRelease)
mapfile -t apks < <(find телефон/build/outputs/apk/release -maxdepth 1 -name '*.apk' -type f)
[[ "${#apks[@]}" == 1 ]]
install -m644 "${apks[0]}" "$out/Polka-$version-arm64.apk"
# Validate package identities, normalized metadata, exact binary match and signature.
scripts/verify-release.sh "$version" "$out" "$epoch" "$dist"
(cd "$out"; sha256sum "Polka-$version-arm64.apk" "Polka-$version-fedora-x86_64.tar.gz" "polka-$version-1$dist.x86_64.rpm" > SHA256SUMS; sha256sum -c SHA256SUMS)
mv -T --no-clobber "$out" "$release"
[[ ! -e "$out" ]] || { echo 'Concurrent release output detected; refusing overwrite.' >&2; exit 1; }
printf 'Verified release assets: %s\n' "$release"
