package org.folderworx

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import org.folderworx.archive.ArchiveFileSystem
import org.folderworx.archive.Packing
import org.folderworx.data.Prefs
import org.folderworx.data.Settings
import org.folderworx.data.Volumes
import org.folderworx.link.Links
import org.folderworx.link.PeerFileSystem
import org.folderworx.net.DavFileSystem
import org.folderworx.net.DriveFileSystem
import org.folderworx.net.FtpFileSystem
import org.folderworx.net.ServerStore
import org.folderworx.net.SftpFileSystem
import org.folderworx.net.SmbFileSystem
import org.folderworx.ops.Jobs
import org.folderworx.ops.Trash
import org.folderworx.search.FileIndex
import org.folderworx.ui.Opener
import org.folderworx.ui.Platform
import org.folderworx.ui.Thumbnails
import org.folderworx.vfs.Vfs

/** App-wide objects. File operations outlive any one screen. */
interface AppGraph {
    val scope: CoroutineScope
    val platform: Platform
    val settings: Settings
    /** Null until the settings have been read. */
    val prefs: StateFlow<Prefs?>
    val volumes: Volumes
    val servers: ServerStore
    val sftp: SftpFileSystem
    val smb: SmbFileSystem
    val ftp: FtpFileSystem
    val dav: DavFileSystem
    val drive: DriveFileSystem
    val vfs: Vfs
    val links: Links
    val devices: PeerFileSystem
    val archives: ArchiveFileSystem
    val packing: Packing
    val trash: Trash
    val jobs: Jobs
    val index: FileIndex
    val thumbnails: Thumbnails
    val opener: Opener
}
