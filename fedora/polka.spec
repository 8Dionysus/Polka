Name:           polka
Version:        2.11
Release:        1%{?dist}
Summary:        Direct Linux and Android file sharing
License:        LicenseRef-Unspecified
URL:            https://github.com/8Dionysus/Polka
BuildArch:      x86_64
AutoReqProv:    no
Requires:       glibc >= 2.39
Requires:       libgcc
Requires:       python3
Requires:       python3-gobject
Requires:       gtk4
Requires:       systemd
Requires:       plocate

%description
Direct mutually authenticated sharing between Fedora and Android,
with a native desktop reader for live phone folders and opt-in synchronization.

%install
install -Dm755 "%{bundle}/polka" "%{buildroot}%{_bindir}/polka"
install -Dm755 "%{bundle}/polka-desktop" "%{buildroot}%{_bindir}/polka-desktop"
install -Dm644 "%{bundle}/polka.desktop" "%{buildroot}%{_datadir}/applications/work.maister.polka.desktop"
install -Dm644 "%{bundle}/polka.svg" "%{buildroot}%{_datadir}/icons/hicolor/scalable/apps/polka.svg"
install -Dm644 "%{bundle}/polka-sync.service" "%{buildroot}%{_prefix}/lib/systemd/user/polka-sync.service"
install -Dm644 "%{bundle}/polka.service" "%{buildroot}%{_prefix}/lib/systemd/user/polka.service"

%files
%{_bindir}/polka
%{_bindir}/polka-desktop
%{_datadir}/applications/work.maister.polka.desktop
%{_datadir}/icons/hicolor/scalable/apps/polka.svg
%{_prefix}/lib/systemd/user/polka.service
%{_prefix}/lib/systemd/user/polka-sync.service
