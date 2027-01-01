package org.folderworx

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.folderworx.data.Settings
import org.folderworx.data.Volumes
import org.folderworx.integration.Opener
import org.folderworx.archive.AndroidArchives
import org.folderworx.archive.ArchiveFileSystem
import org.folderworx.archive.Packing
import org.folderworx.link.AndroidLinkHome
import org.folderworx.link.AndroidRadio
import org.folderworx.link.Links
import org.folderworx.link.PeerFileSystem
import org.folderworx.link.SharedVolume
import org.folderworx.link.WifiDirect
import org.folderworx.net.DavFileSystem
import org.folderworx.net.DriveFileSystem
import org.folderworx.net.FtpFileSystem
import org.folderworx.net.ServerStore
import org.folderworx.net.SftpFileSystem
import org.folderworx.net.SmbFileSystem
import org.folderworx.ops.AndroidJobsHome
import org.folderworx.ops.Jobs
import org.folderworx.ops.Trash
import org.folderworx.search.DeviceIndex
import org.folderworx.ui.Thumbnails
import org.folderworx.vfs.ContentFileSystem
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.SafFileSystem
import org.folderworx.vfs.Vfs
import java.io.File

class FolderWorX : Application() {
    val graph by lazy { AppGraph(this) }
}

/** App-wide objects. File operations outlive any one screen. */
class AppGraph(val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings = Settings(context)
    /** Null until the settings have been read. */
    val prefs = settings.prefs.stateIn(scope, SharingStarted.Eagerly, null)
    val volumes = Volumes(context)
    private val local = LocalFileSystem()
    val servers = ServerStore(context)
    val sftp = SftpFileSystem(servers)
    val smb = SmbFileSystem(servers)
    private val edits = File(context.cacheDir, "edits")
    private val temp = { File.createTempFile("edit", null, edits.apply { mkdirs() }) }
    val ftp = FtpFileSystem(servers, temp)
    val dav = DavFileSystem(servers, temp)
    val drive = DriveFileSystem(servers, temp)
    val vfs = Vfs().register(Location.LOCAL, local).register(ContentFileSystem.SCHEME, ContentFileSystem(context))
        .register(Location.SFTP, sftp).register(Location.SMB, smb).register(Location.FTP, ftp).register(Location.DAV, dav).register(Location.GDRIVE, drive).register(Location.SAF, SafFileSystem(context))
    val links = Links(File(context.filesDir, "devices.json"), scope, local, { volumes.list().map { SharedVolume(it.name, it.location.path) } }, AndroidRadio(context), WifiDirect(context), AndroidLinkHome(context))
    val devices = PeerFileSystem(links::find).also { vfs.register(Location.PEER, it) }
    val archives = ArchiveFileSystem(vfs, File(context.cacheDir, "unpacked"), AndroidArchives).also { vfs.register(Location.ARCHIVE, it) }
    val packing = Packing(vfs, archives)
    val trash = Trash(local) { volumes.roots() }
    val jobs = Jobs(AndroidJobsHome(context), scope, vfs, trash)
    val index = DeviceIndex(context, vfs)
    val thumbnails = Thumbnails(context, vfs) { it.scheme == Location.PEER && devices.isSlow(it) }
    val opener = Opener(context, vfs)

    init {
        scope.launch(Dispatchers.IO) { thumbnails.trim() }
        // Left over if the app was ended in the middle of something.
        val start = System.currentTimeMillis()
        scope.launch(Dispatchers.IO) { edits.listFiles()?.filter { it.lastModified() < start - 86_400_000 }?.forEach { it.delete() } }
    }
}
