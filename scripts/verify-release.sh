#!/usr/bin/env bash
set -euo pipefail
umask 077
root="$(cd "$(dirname "$0")/.." && pwd)"
version="${1:?version}"; out="$(realpath "${2:?output directory}")"; epoch="${3:?git epoch}"
dist="${4:-.fc45}"
[[ "$version" =~ ^[0-9]+\.[0-9]+(\.[0-9]+)?$ && "$epoch" =~ ^[0-9]+$ && "$dist" =~ ^\.fc[0-9]+$ ]]
tools="${ANDROID_HOME:?SDK required}/build-tools/37.0.0"
apk="$out/Polka-$version-arm64.apk"; tarball="$out/Polka-$version-fedora-x86_64.tar.gz"
rpmfile="$out/polka-$version-1$dist.x86_64.rpm"
report="$("$tools/apksigner" verify --verbose --print-certs "$apk")"
grep -q '^Number of signers: 1$' <<<"$report"
grep -q 'certificate SHA-256 digest: 4fd58d240c3c38cc5cbd30519fec7beff0ff447077600131b84de5f690e4ecab' <<<"$report"
metadata="$("$tools/aapt2" dump badging "$apk")"
code="$(sed -nE 's/.*versionCode = ([0-9]+).*/\1/p' "$root/телефон/build.gradle.kts")"
grep -Fq "package: name='work.maister.polka'" <<<"$metadata"
grep -Fq "versionName='$version'" <<<"$metadata"
grep -Fq "versionCode='$code'" <<<"$metadata"
grep -Fq "native-code: 'arm64-v8a'" <<<"$metadata"
# Inspect actual archive entries for owner build paths and obvious private key/credential markers.
python3 - "$apk" "$HOME" "$root" <<'PYAPK'
import re,sys,zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    private=[p.encode()+b"/" for p in sys.argv[2:] if p and p!="/"]
    pattern=re.compile(rb"(?:-----BEGIN (?:RSA |EC |OPENSSH |ENCRYPTED )?PRIVATE KEY-----|gh[pousr]_[A-Za-z0-9_]{30,}|github_pat_[A-Za-z0-9_]{30,})")
    for i in z.infolist():
        if i.filename.startswith(("META-INF/","lib/")) or i.filename.endswith((".dex",".xml")):
            b=z.read(i)
            assert not any(p in b for p in private) and not pattern.search(b), "Private marker in APK entry: "+i.filename
PYAPK
stage="$(mktemp -d)"; trap 'rm -rf -- "$stage"' EXIT
python3 - "$tarball" "$version" "$epoch" <<'PY'
import sys,tarfile
mname="Polka-"+sys.argv[2]+"-fedora-x86_64"
files={"polka","polka-desktop","install.sh","polka.desktop","polka.svg","polka-sync.service"}
with tarfile.open(sys.argv[1]) as t:
    seen=set()
    for m in t:
        assert m.uid==0 and m.gid==0 and m.mtime==int(sys.argv[3]), m.name
        if m.isdir(): assert m.name==mname, m.name
        else:
            assert m.isfile() and m.name.startswith(mname+"/"),m.name
            p=m.name.removeprefix(mname+"/")
            assert p in files and p not in seen,p;seen.add(p)
    assert seen==files,seen
PY
tar -xzf "$tarball" -C "$stage" --no-same-owner
tarroot="$stage/Polka-$version-fedora-x86_64"
binary="$tarroot/polka"
file "$binary" | grep -q 'x86-64'
# Owner paths are checked dynamically, never hardcoded in the repository.
patterns=(-e "$HOME/" -e "$root/")
[[ -z "${CARGO_HOME:-}" || "$CARGO_HOME" == / ]] || patterns+=(-e "$CARGO_HOME/")
if strings "$binary" | grep -F "${patterns[@]}" >/dev/null; then
    echo 'Private build path detected in host binary.' >&2;exit 1
fi
python3 -m py_compile "$tarroot/polka-desktop"
rpm -K --nosignature "$rpmfile"
[[ "$(rpm -qp --qf '%{NAME} %{VERSION} %{RELEASE} %{ARCH} %{BUILDHOST} %{BUILDTIME}' "$rpmfile")" == "polka $version 1$dist x86_64 release.local $epoch" ]]
python3 - "$rpmfile" "$epoch" <<'PY'
import subprocess,sys
# Ensure the expected runtime payload only, neutral ownership and mtime.
rpm=sys.argv[1]; epoch=int(sys.argv[2])
expected={"/usr/bin/polka","/usr/bin/polka-desktop","/usr/share/applications/work.maister.polka.desktop","/usr/share/icons/hicolor/scalable/apps/polka.svg","/usr/lib/systemd/user/polka.service","/usr/lib/systemd/user/polka-sync.service"}
raw=subprocess.check_output(["rpm","-qp","--qf","[%{FILENAMES}\t%{FILEUSERNAME}\t%{FILEGROUPNAME}\t%{FILEMTIMES}\n]",rpm],text=True)
seen=set()
for l in raw.splitlines():
    p,u,g,t=l.split("\t")
    assert p in expected and u==g=="root" and int(t)==epoch, l
    seen.add(p)
assert seen==expected,seen
PY
mkdir "$stage/rpm"
rpm2cpio "$rpmfile" | (cd "$stage/rpm"; cpio -idm --quiet --no-absolute-filenames)
cmp "$binary" "$stage/rpm/usr/bin/polka"
cmp "$tarroot/polka-desktop" "$stage/rpm/usr/bin/polka-desktop"
printf 'Verified APK signer/identity, normalized Fedora RPM/archive and exact shared binary.\n'
