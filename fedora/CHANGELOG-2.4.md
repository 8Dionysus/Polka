## Added
- Android → Fedora: choose a phone folder and browse it live from the desktop, downloading only selected files.
- Native GTK4 desktop launcher and per-user Fedora installer.

## Changed
- Two-way access reuses Polka’s paired mutual-TLS connection; Android sharing is read-only and active while its sharing screen is open.
- Phone listing refreshes automatically. Downloads are atomic and never overwrite existing files.

## Preview
- Requires Android 14+ and Fedora x86-64 with GTK4/PyGObject.
- Foreground sharing only; background synchronization, remote editing and conflict resolution are not included.

Verified on Fedora 45 and Android 35 emulator: pairing, folder selection, listing, byte-identical transfer, live refresh, stop sharing; unknown clients rejected. Physical phone validation still pending.
