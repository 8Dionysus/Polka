#!/bin/sh
# Package an already built and tested Linux binary. No installation or signing.
set -eu
test "$#" = 3 || { echo "Usage: package.sh BINARY VERSION OUTPUT-DIR" >&2; exit 2; }
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
case "$2" in *[!0-9.]*|'') exit 2;; esac
mkdir -p "$3"
out=$(CDPATH= cd -- "$3" && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT HUP INT TERM
name="Polka-$2-fedora-x86_64"
mkdir "$tmp/$name"
install -m755 "$1" "$here/polka-desktop" "$here/install.sh" "$tmp/$name/"
# Normalize the binary's name for the desktop entry and installer.
test "$(basename "$1")" = polka || mv "$tmp/$name/$(basename "$1")" "$tmp/$name/polka"
install -m644 "$here/polka.desktop" "$here/polka.svg" "$here/polka-sync.service" "$tmp/$name/"
epoch="${SOURCE_DATE_EPOCH:-0}"
case "$epoch" in *[!0-9]*|'') exit 2;; esac
tar --sort=name --mtime="@$epoch" --owner=0 --group=0 --numeric-owner -C "$tmp" -cf - "$name" | gzip -n > "$out/$name.tar.gz"
printf '%s\n' "$out/$name.tar.gz"
