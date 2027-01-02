# FolderWorX

An open-source file manager for Android, Windows and Linux: find a file, open it. On phones and tablets it is made for touch, on a PC
for mouse and keyboard, and the two connect to each other.

**[Download](https://tomerhome.org/utils/android/#folderworx)**

- **Find**: the search box is always there. It looks in the current folder, its subfolders and the rest of the device as
  you type. Filter by kind, date and size. The start screen shows recent files, favorites and storage.
- **Go to an address**: type or paste a path, or an address such as `sftp://server/folder`. On a PC, click the empty part of
  the path or press Ctrl+L.
- **Terminal** (PC): open any folder in the terminal program of your choice, from its menu or with F4. On SFTP servers, that
  is an SSH session.
- **Open**: one tap opens a file in its app, including straight from a server or an archive, without copying it first.
  "Open with" can be remembered for each file type.
- **Servers**: Windows and Samba shares (SMB 2 and 3), SFTP with a password or a private key, FTP with or without
  encryption (FTPS), and WebDAV, which Nextcloud, ownCloud and many network drives offer. They work like any
  other folder, and they also appear in Android's own Open and Save dialogs, so every app can use them.
- **Google Drive**: with an access key of your own, which is free and takes about ten minutes to make; the app shows how.
  Google's own documents open as Word, Excel and PowerPoint files.
- **Manage**: copy, move, rename many files at once with a preview, trash with undo, tabs, sortable columns, compact list
  and thumbnails. Copies run in the background and can be paused. A file only gets its name once it is complete, and a
  move deletes the original only after the copy has arrived.
- **Your other devices**: connect two devices that run FolderWorX, on Android, Windows or Linux, and see their folders next to each other.
  They find each other on your network or over Bluetooth, and copy over Wi-Fi, directly between the two if there is no
  router (not between two PCs). If Wi-Fi goes
  away, the copy continues over Bluetooth. You confirm a code on both screens once; everything is encrypted.
- **Archives**: look into and extract ZIP, 7z, TAR (gz, bz2, xz, zst) and RAR. Password-protected ZIP files work;
  encrypted 7z and RAR files don't. Creates ZIP files.
- **Text** (Android): a viewer and editor with find and replace that keeps the file's encoding and line endings.
- **Two folders**, when you want them: side by side or one above the other, with compare and one-way sync.
- **Storage used**: which folders and files take up the space.

No ads, no accounts, no tracking. The app only connects to the servers and devices you add. Passwords are encrypted with a key that
stays on the device; on a PC, Windows or the Linux desktop's password store protects them.

Requires Android 11 or later, 64-bit Windows 10 or 11, or 64-bit Linux, both on Intel or AMD. On Android, the app needs the "All files" permission, and Android 17 also asks before it may reach
devices on your network. Without root, Android does not let any app see other apps' `Android/data` and `Android/obb`
folders.

## Build

```
./gradlew testDebugUnitTest lintDebug assembleDebug
```

The server tests need a throwaway server, see [testserver](testserver/README.md). The archive tests run on a device
or emulator: `./gradlew connectedDebugAndroidTest`. See [PLAN.md](PLAN.md) for the design.

The PC app: `./gradlew :desktop:run`, its tests: `./gradlew :desktop:test`. `packaging/linux.sh` makes the .deb, the .rpm
and the portable .tar.gz in `build/packages`. They bring their own Java and libarchive, and run on 64-bit Intel and AMD
systems with glibc 2.28 or later, such as Debian 10, Ubuntu 20.04, Fedora 29 and newer. `packaging/windows.sh` makes the Windows installer and the portable .zip, also on
Linux; `packaging/windows/check.ps1` then tries them on Windows.

## License

GNU General Public License, version 3. Parts of the SFTP and archive code are adapted from
[Material Files](https://github.com/zhanghai/MaterialFiles), © Hai Zhang. The app lists all libraries it uses under
Settings, Open source licenses.
