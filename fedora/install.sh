#!/bin/sh
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if ! /usr/bin/python3 -c 'import gi; gi.require_version("Gtk","4.0"); from gi.repository import Gtk'; then
    echo "Install Fedora dependencies: sudo dnf install python3-gobject gtk4" >&2; exit 1
fi
install -Dm755 "$here/polka" "$HOME/.local/bin/polka"
install -Dm755 "$here/polka-desktop" "$HOME/.local/bin/polka-desktop"
install -Dm644 "$here/polka.desktop" "$HOME/.local/share/applications/work.maister.polka.desktop"
install -Dm644 "$here/polka.svg" "$HOME/.local/share/icons/hicolor/scalable/apps/polka.svg"
unit="$HOME/.config/systemd/user/polka.service"
if [ ! -f "$unit" ]; then
    mkdir -p "$(dirname "$unit")"
    cat > "$unit" <<'UNIT'
[Unit]
Description=Polka file sharing
[Service]
ExecStart=%h/.local/bin/polka служба
Restart=on-failure
NoNewPrivileges=yes
UMask=0077
[Install]
WantedBy=default.target
UNIT
fi
# Install the opt-in unit without starting or enabling it. The Pairs UI controls it.
sync_unit="$HOME/.config/systemd/user/polka-sync.service"
mkdir -p "$(dirname "$sync_unit")"
sed 's@ExecStart=/usr/bin/polka-desktop @ExecStart=%h/.local/bin/polka-desktop @' "$here/polka-sync.service" > "$sync_unit"
chmod 644 "$sync_unit"
systemctl --user daemon-reload
systemctl --user enable polka.service
systemctl --user restart polka.service
printf 'Installed. Open Polka from the application menu.\n'
