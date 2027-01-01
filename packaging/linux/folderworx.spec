# Packs the files that linux.sh has laid out in the folder "stage".
Name: folderworx
Version: %{version}
Release: 1
Summary: File manager for finding files and opening them
License: GPL-3.0-only
URL: https://github.com/StevenTomer/folderworx
BuildArch: x86_64
# It brings its own libraries, and nobody else should use those.
AutoReqProv: no
Requires: glibc >= 2.28
Requires: libstdc++.so.6()(64bit)
Requires: libX11.so.6()(64bit)
Requires: libXext.so.6()(64bit)
Requires: libXi.so.6()(64bit)
Requires: libXrender.so.1()(64bit)
Requires: libXtst.so.6()(64bit)
Requires: libGL.so.1()(64bit)
Requires: libfontconfig.so.1()(64bit)
Requires: xdg-utils
Recommends: NetworkManager
Recommends: bluez
%global debug_package %{nil}
%global _build_id_links none
%global __os_install_post %{nil}

%description
Works the same on Linux and on Android. Opens files on this computer, on
Windows shares, SFTP, FTP and WebDAV servers, on Google Drive and on
connected Android devices, and looks into archives.

%install
cp -a %{stage}/. %{buildroot}/

%files
/usr/bin/folderworx
/usr/lib/folderworx
/usr/share/applications/folderworx.desktop
/usr/share/icons/hicolor/scalable/apps/folderworx.svg
/usr/share/icons/hicolor/512x512/apps/folderworx.png
/usr/share/metainfo/org.folderworx.FolderWorX.metainfo.xml
%doc /usr/share/doc/folderworx
