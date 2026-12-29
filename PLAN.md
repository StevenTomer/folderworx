# FolderWorX: a desktop-style file manager for Android

## Context

Android file managers feel simplistic and bury the tools you need. FolderWorX should have the clean, capable feel of a desktop file manager, operated by touch.

**Its main job is finding a file and opening it.** Every layout decision favors that. Managing files comes second, and the two-folder view is an optional mode for transfers. SMB and SFTP locations work like local folders, and the app works with other apps. It needs full file access, but not root.

**Decided by the user**
- Finding and opening files is the primary use; the two-folder view is not the primary interface.
- Touch is the primary input. A keyboard may work, but nothing is designed around it.
- Tablet and phone matter equally.
- Two-pane mode is optional, with a modern look and NC behavior (active and target pane).
- The first release includes archives, a text viewer/editor, folder compare/sync and storage usage.
- Name: FolderWorX. No Android app or GitHub project by that name turned up. The nearest match is FolderWorks, a small Windows file-counting utility.

**Chosen by me (easy to change now)**
- Project `~/dev/folderworx`, package `org.folderworx`, license GPL-3.0, so tested code from Material Files (GPL-3.0) can be adapted. Consequence: no closed version could include that code.
- minSdk 30: this is where all-files access starts, and it covers the Android 11 tablet. compileSdk 37.2, targetSdk 37.
- No ads, accounts or analytics.

## Interface

```
Tablet / landscape                       Phone
+-----------+-------------------------+  +----------------------+
| Recent    | [ Search files        ] |  | = [ Search files   ] |
| FAVORITES | <  Internal > Documents |  | Internal > Documents |
|  Download |  [All][Docs][Images]..  |  | [All][Docs][Images]  |
|  Documents| Name ^    Size Modified |  | Name ^          view |
| DEVICE    | > Taxes   12   Mar 3    |  | > Taxes              |
|  Internal |   lease   1 MB Apr 9    |  |   12 items, Mar 3    |
|  SD card  |   notes   4 KB Apr 11   |  |   lease.pdf          |
| NETWORK   |                         |  |   1.2 MB, Apr 9      |
|  nas      |-------------------------|  |----------------------|
|  web      | New Paste Sort View More|  | New Paste Sort View :|
+-----------+-------------------------+  +----------------------+
With files selected, the bottom bar becomes:
  Open with | Share | Copy | Move | Rename | Delete | More
```

**Finding**
- **Search box always on screen.** It filters the current folder as you type, then lists matches from subfolders and the rest of the device below, each with its folder.
- **Fast results:** Android's own file index answers first. A live scan then adds what the index misses, such as hidden files. On servers, search scans from the current folder, shows progress and can be stopped.
- **Filters** by type (documents, images, video, audio, archives, APKs), date and size, for both folders and searches.
- **Start screen** (can be changed to a fixed folder): recent files, favorites, storage locations and servers.
- **Sidebar** for one-tap jumps to favorites and locations; a drawer on phones.
- **Breadcrumbs:** tap any level to jump there. Long-press to copy or enter a path.
- Each folder remembers its sort, view and scroll position. Returning from an opened file lands exactly where you were.
- Readable long names (wrapped, never cut in the middle without a way to see them), real thumbnails, and a fast-scroll handle.

**Opening**
- **One tap opens** the file in its default app. "Open with" is one step away, and the choice can be remembered per file type.
- Folders and archives open in place, text files in the built-in viewer unless another app is preferred.
- Network files open directly by streaming, with visible progress and cancel when an app needs a full copy.
- From a search result or recent file: "Show in folder".

**Managing**
- Long-press selects, further taps add, and dragging down the icons selects a range. Actions appear in the bottom bar, within thumb reach.
- Long-press and drag moves files to a folder or a sidebar location.
- Views: details with sortable columns, compact list, thumbnail grid. Touch targets are at least 48 dp.
- Tabs are available from More and appear only when more than one is open.
- Also: batch rename with preview, properties (total size, dates, permissions, SHA-256).

**Two-pane mode (optional, off by default)**
- Started from More or by "Copy/Move using two panes". Leaving it returns to the normal view.
- Active and target panes, stacked in portrait and side by side in landscape. Touch buttons: Copy, Move, New folder, Delete, Swap, Compare. A confirmation shows the editable destination.

**Keyboard and mouse:** standard system behavior plus a few common shortcuts (copy, paste, select all, search, right-click menu). There are no key labels in the interface, and every feature is reachable by touch.

Light, dark and Material You colors.

## Architecture

Kotlin, Compose and coroutines in one `app` module, matching the other apps. Everything above the file layer works on one interface, so every feature works in every location that supports it.

| Package | Responsibility |
|---|---|
| `vfs/` | `Location` (scheme, server id, path), `Entry`, `FileSystem` (streamed list, stat, random-access read, write, rename, delete, mkdir, set time, capabilities) |
| `vfs/local`, `saf`, `smb`, `sftp`, `archive` | One implementation each |
| `net/` | Saved servers, encrypted credentials, connection pool and reconnect, discovery |
| `ops/` | Transfer queue, conflict handling, trash, undo, foreground service |
| `search/` | Device index query, live scan, filters, recent files |
| `compare/`, `usage/`, `text/` | The extras |
| `integration/` | Providers and activities used by other apps |
| `ui/` | Browser, pane, sidebar, toolbar, dialogs, theme |
| `data/` | Settings (DataStore) |

**Storage**
- Local files use `java.io`/`java.nio` with `MANAGE_EXTERNAL_STORAGE`. Volumes come from `StorageManager`.
- USB drives with no readable path fall back to Android's folder picker (`saf`).
- After changes, the media library is told, so galleries stay correct.

**SMB:** `com.hierynomus:smbj` 0.15.0, SMB 2 and 3 only (no insecure SMB1). Guest, user/password and domain sign-in. Shares are listed through `com.rapid7.client:dcerpc`; if a server refuses, the user types the share name. Use server-side copy within a server where supported.

**SFTP:** `com.hierynomus:sshj` 0.50.0. Password, or imported Ed25519/RSA/ECDSA key with passphrase. The host key is shown on first connection, and a changed key blocks the connection with a clear warning.

**Discovery:** mDNS for NAS, Mac and Linux, and WS-Discovery for Windows PCs. Manual entry always works.

**Credentials:** encrypted with an Android Keystore key and excluded from backup, with an "ask every time" option.

**Transfers**
- Queue with progress, speed, pause, cancel and a notification, run in a `dataSync` foreground service.
- Android 15+ limits that service type to 6 hours a day in the background. On timeout the queue pauses and can be resumed.
- Data goes to a temporary `.fwxpart` file and is renamed on success, so a dropped connection never leaves a file that looks complete.
- A move between locations deletes the source only after the copy is complete and its size matches.
- Conflicts: skip, replace, replace if newer, keep both, with "apply to all".
- Local deletes go to a per-volume trash folder with undo. Network deletes are permanent, and the confirmation says so.

**Extras**
- **Archives:** libarchive. Browse and extract ZIP, TAR (gz/bz2/xz), 7z and RAR, including password-protected ZIP; create ZIP. Reject entries that would extract outside the destination. Confirm RAR and password support with sample files before promising them in the README.
- **Text:** sora-editor with find/replace, line numbers, encoding and line-ending preservation, undo. Files over about 5 MB open read-only in chunks. Warn if the file changed on the server before saving.
- **Compare/sync:** compare panes by name, size and time (2-second tolerance), optionally by content. Marks missing, newer and different files. Sync is one-way with a full preview, and deleting extras is off by default.
- **Storage usage:** sorted size bars per folder with drill-down, plus a largest-files list.

## Android integration

- **Open files in other apps**, with "Open with" and write access, so edits save back, including to SMB and SFTP. Network files are streamed through `openProxyFileDescriptor`, so video can seek without a full download.
- **Share out**, single or multiple. **Share in:** "Save to FolderWorX" with a destination chooser (`SEND`, `SEND_MULTIPLE`).
- **Be the picker:** handle `GET_CONTENT`, with single and multiple selection and type filtering.
- **System picker:** a `DocumentsProvider` adds the saved servers to Android's own Open/Save dialogs, so any app can use SMB and SFTP files. Apps cannot replace that system dialog itself.
- **Drag and drop** to and from other apps in split screen.
- Opens folder links from other apps, home-screen shortcuts to folders, opens archives, installs APKs through the system installer.

## Permissions

An explanation screen comes first, as in Sonifactory.
- All-files access: required.
- Notifications: optional.
- Local network (`ACCESS_LOCAL_NETWORK`, Android 17+): asked only when adding or discovering a server. Without it connections simply time out, so the app must check and say so.
- Install packages: asked only when opening an APK.

**Limits without root:** Android blocks other apps' `Android/data` and `Android/obb` folders on current versions, even with all-files access. The app says so instead of showing an empty folder.

## Reuse from existing projects

- `sonifactory/app/build.gradle.kts`, `gradle/libs.versions.toml`, `.github/workflows/build.yml`: build, signing and CI template.
- `sonifactory/.../ui/PermissionsScreen.kt`: `PermissionCard` and the resume-refresh pattern.
- `sonifactory/.../record/RecorderService.kt`: foreground service and notification actions.
- `sonifactory/.../data/Settings.kt`: DataStore pattern. `formatSize` in `sonifactory/.../ui/Theme.kt`.

## Open source libraries

Versions and activity checked 2026-12-28.

| Part | Library | License |
|---|---|---|
| SMB | `com.hierynomus:smbj` 0.15.0 | Apache-2.0 (confirm) |
| SMB share list | `com.rapid7.client:dcerpc` 0.12.13 | BSD-style (confirm) |
| SFTP | `com.hierynomus:sshj` 0.50.0 | Apache-2.0 |
| Archives | `me.zhanghai.android.libarchive:library` 1.1.7 | Apache-2.0 |
| Text editor | `io.github.rosemoe:editor` 0.24.7 | LGPL-2.1 |
| Encoding detection | `com.github.albfernandez:juniversalchardet` 2.5.2 | MPL/GPL/LGPL (confirm) |
| Thumbnails | Android's own thumbnailing (Coil turned out not to be needed) | |

- **Adapt from Material Files** (`github.com/zhanghai/MaterialFiles`), keeping its copyright notices: `provider/smb/client`, `provider/sftp/client` (including `SecurityProviderHelper.kt` for the Bouncy Castle conflict), `provider/archive/archiver`, and its dependency exclusions in `app/build.gradle`.
- It uses smbj 0.11.5 with the same `dcerpc`. If `dcerpc` fails with smbj 0.15.0, use the newest smbj that works.
- Not a fork: its interface uses the older Android view system, and the interface is what must differ.
- Confirm every license marked above before adding it. An "Open source licenses" screen lists them all.

## Build order

Each step ends in an installable, tested app and a local commit.

1. **Find and open:** project, permissions, `vfs`, local storage, start screen, sidebar, folder views, search, filters, recents, thumbnails, open and open-with.
2. **Manage:** selection, transfer queue, conflicts, trash, undo, batch rename, properties, tabs.
3. **SFTP and SMB:** first prove both libraries in a minified release build on Android 11 and 17 (Bouncy Castle and R8 are the main risk), then servers, credentials, discovery and streaming open.
4. **Android integration:** share, picker, DocumentsProvider, drag and drop.
5. **Extras:** archives, text editor, storage usage.
6. **Two-pane mode and compare/sync.**
7. **Release 0.1.0:** README, icon, signing key. Ask before creating the public GitHub repo and before publishing to the tomerhome.org page.

`PLAN.md` in the repo carries this design forward.

## Verification

- **Main job first:** on phone and tablet, by touch alone: find a known file by name, by browsing and through recents, then open it. From the start screen, a recent file takes one tap; a named file takes typing part of its name and one tap. Back returns to the same place.
- **Unit tests:** paths, sorting, conflict rules, batch rename, compare, archive path safety, text encodings. One shared contract test suite runs against every `FileSystem`.
- **Real protocols:** Samba and OpenSSH in throwaway Docker containers with test-only data, bound to localhost and reached from the emulator at `10.0.2.2`. Existing containers are not touched.
- **Failure tests:** drop the connection mid-copy, fill the disk, change a host key, wrong password, cancel a move. In every case the source must survive.
- **Emulators:** the existing `Pixel_API37`, plus an Android 11 tablet image to install. Check phone and tablet, portrait and landscape, with screenshots.
- **Integration:** attach a file from another app, save into an SMB share through the system dialog, edit an SFTP file in another app and confirm it saves back.
- **Scale:** a 10,000-file folder scrolls smoothly, search on a device with 100,000 files shows first results without a noticeable wait, and a multi-gigabyte copy matches by SHA-256.
- `./gradlew testDebugUnitTest lintDebug assembleRelease` passes, and the minified release APK is the one tested.
- **Needs the user:** real NAS and Windows PC, SD card and USB drive, Samsung or other vendor quirks.

## Not in the first release

Cloud drives, FTP/WebDAV (both added in 0.3.0), creating RAR or password-protected archives, two-way sync, root access.

## Two devices (0.2.0)

- `link/`: `Secure` (TLS 1.3 with a key per device, and the pairing code), `Channel` (questions and answers on one connection), `Peer`
  (a device over one or more connections, `Host` answering for this one, `PeerFileSystem`), `Links` (Bluetooth, sharing, known devices),
  `WifiDirect`, `LinkService`.
- Bluetooth finds the device and stays connected. Data uses the network both are on, else Wi-Fi Direct, else Bluetooth. Questions
  that are safe to repeat are asked again over another connection when one breaks.
- An unknown device is refused unless "Connect a device" is open on both. The code is made from both keys and two random numbers,
  one of them committed to beforehand.
- Only storage volumes are reachable. Deleting on the other device is permanent, as on a server.

## FTP and WebDAV (0.3.0)

- `net/FtpFileSystem`: Apache Commons Net. A connection does one thing at a time, so up to four are lent out per server, fewer if the
  server refuses more. Data connections resume the TLS session of the main one, which strict servers demand.
- `net/DavFileSystem`: OkHttp, with its own Basic and Digest login and a streaming reader for folder lists. Redirects are not followed.
- `net/Certificates`: a certificate Android accepts is fine; any other is confirmed once by its fingerprint, like an SSH host key.
  Encryption is on by default, and the app never falls back to an open connection by itself.
- Both only take whole files, so a file opened for writing is edited in a local copy and sent on closing. If that fails, the copy is
  put into Download.
- Deleting: WebDAV servers delete full folders without asking, so the app looks first. FTP servers pass off links as folders when asked
  directly, so the parent's listing decides.
- Dates: most WebDAV servers can't keep a file's date, and old FTP servers list it only roughly. Comparing then goes by size.

## Google Drive (0.4.0)

- Google only reviews apps for full Drive access at great effort, and limits unreviewed ones to 100 people. So everyone makes a key
  of their own (type "Desktop app"), which the app reads from the file Google offers. No Google library is needed.
- `net/GoogleLogin`: sign-in in the browser with PKCE; the answer comes back over 127.0.0.1 (Android 17 wants
  `USE_LOOPBACK_INTERFACE` for that), or is pasted. The network part waits until the app is on screen again.
- `net/DriveFileSystem`: Drive knows files by id, and allows the same name twice and slashes in names. Paths are made up from the
  folder lists; of two equal names the older one keeps it. What the app changed itself is remembered for a minute, as Google's lists lag.
- Existing files get new contents rather than being replaced, so they stay shared and keep their versions. Deleting means Drive's trash.
- Google's own documents are converted when read and can't be written.
- `FakeDrive` in the unit tests runs the shared file system tests without Google.
