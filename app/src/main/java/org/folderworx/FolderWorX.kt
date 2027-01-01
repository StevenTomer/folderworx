package org.folderworx

import android.app.Application
import android.content.Context
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.folderworx.data.Settings
import org.folderworx.data.AndroidVolumes
import org.folderworx.integration.AndroidOpener
import org.folderworx.integration.Mime
import org.folderworx.net.AndroidVault
import org.folderworx.ui.AndroidPlatform
import org.folderworx.archive.AndroidArchives
import org.folderworx.archive.ArchiveFileSystem
import org.folderworx.archive.Packing
import org.folderworx.link.AndroidLan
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
import org.folderworx.ops.FolderTrash
import org.folderworx.search.DeviceIndex
import org.folderworx.ui.AndroidThumbnails
import org.folderworx.vfs.ContentFileSystem
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.SafFileSystem
import org.folderworx.vfs.Vfs
import java.io.File

private val Context.store by preferencesDataStore("settings")

class FolderWorX : Application() {
    init {
        Mime.system = { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
    }

    val graph by lazy { AndroidGraph(this) }
}

class AndroidGraph(val context: Context) : AppGraph {
    override val platform = AndroidPlatform(context)
    override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override val settings = Settings(context.store) { listOf("Download", "Documents", "DCIM", "Pictures", "Music").map { AndroidVolumes.internal.child(it) } }
    override val prefs = settings.prefs.stateIn(scope, SharingStarted.Eagerly, null)
    override val volumes = AndroidVolumes(context)
    private val local = LocalFileSystem()
    override val servers = ServerStore(context.filesDir, AndroidVault) {
        context.contentResolver.notifyChange(DocumentsContract.buildRootsUri("${BuildConfig.APPLICATION_ID}.documents"), null)
    }
    override val sftp = SftpFileSystem(servers)
    override val smb = SmbFileSystem(servers)
    private val edits = File(context.cacheDir, "edits")
    private val temp = { File.createTempFile("edit", null, edits.apply { mkdirs() }) }
    override val ftp = FtpFileSystem(servers, temp)
    override val dav = DavFileSystem(servers, temp)
    override val drive = DriveFileSystem(servers, temp)
    override val vfs = Vfs().register(Location.LOCAL, local).register(ContentFileSystem.SCHEME, ContentFileSystem(context))
        .register(Location.SFTP, sftp).register(Location.SMB, smb).register(Location.FTP, ftp).register(Location.DAV, dav).register(Location.GDRIVE, drive).register(Location.SAF, SafFileSystem(context))
    override val links = Links(File(context.filesDir, "devices.json"), scope, local, { volumes.list().map { SharedVolume(it.name, it.location.path) } }, AndroidRadio(context), WifiDirect(context), AndroidLinkHome(context), AndroidLan(context))
    override val devices = PeerFileSystem(links::find).also { vfs.register(Location.PEER, it) }
    override val archives = ArchiveFileSystem(vfs, File(context.cacheDir, "unpacked"), AndroidArchives).also { vfs.register(Location.ARCHIVE, it) }
    override val packing = Packing(vfs, archives)
    override val trash = FolderTrash(local) { volumes.roots() }
    override val jobs = Jobs(AndroidJobsHome(context), scope, vfs, trash)
    override val index = DeviceIndex(context, vfs)
    override val thumbnails = AndroidThumbnails(context, vfs) { it.scheme == Location.PEER && devices.isSlow(it) }
    override val opener = AndroidOpener(context, vfs)

    init {
        scope.launch(Dispatchers.IO) { thumbnails.trim() }
        // Left over if the app was ended in the middle of something.
        val start = System.currentTimeMillis()
        scope.launch(Dispatchers.IO) { edits.listFiles()?.filter { it.lastModified() < start - 86_400_000 }?.forEach { it.delete() } }
    }
}
