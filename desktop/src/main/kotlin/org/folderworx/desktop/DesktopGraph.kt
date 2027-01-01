package org.folderworx.desktop

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.folderworx.AppGraph
import org.folderworx.archive.ArchiveFileSystem
import org.folderworx.archive.Packing
import org.folderworx.data.Settings
import org.folderworx.integration.Mime
import org.folderworx.link.Identity
import org.folderworx.link.LinkHome
import org.folderworx.link.Links
import org.folderworx.link.PeerFileSystem
import org.folderworx.link.PrivateWifi
import org.folderworx.link.Radio
import org.folderworx.link.RadioDoor
import org.folderworx.link.SharedVolume
import org.folderworx.net.DavFileSystem
import org.folderworx.net.DriveFileSystem
import org.folderworx.net.FtpFileSystem
import org.folderworx.net.ServerStore
import org.folderworx.net.SftpFileSystem
import org.folderworx.net.SmbFileSystem
import org.folderworx.ops.Jobs
import org.folderworx.ops.JobsHome
import org.folderworx.ui.Platform
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import java.io.File
import java.io.IOException
import java.net.Socket

/** App-wide objects on a PC. */
class DesktopGraph(override val platform: Platform = DesktopPlatform(), home: String = Folders.home, config: File = Folders.config, data: File = Folders.data, cache: File = Folders.cache, trashFolder: File = File(Folders.dataHome, "Trash"), mounts: () -> List<Mount> = { Mount.all() }) : AppGraph {
    init {
        Mime.system = XdgTypes::of
        listOf(config, data, cache).forEach { it.makePrivateFolder() }
    }

    val configFolder = config
    override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override val settings = Settings(PreferenceDataStoreFactory.create { File(config, "settings.preferences_pb") }) { Folders.own }
    override val prefs = settings.prefs.stateIn(scope, SharingStarted.Eagerly, null)
    override val volumes = LinuxVolumes(home, mounts)
    private val local = LocalFileSystem { "You don’t have permission for “$it”." }
    override val servers = ServerStore(data, FileVault(File(data, "key")))
    override val sftp = SftpFileSystem(servers)
    override val smb = SmbFileSystem(servers)
    private val edits = File(cache, "edits")
    private val temp = { File.createTempFile("edit", null, edits.makePrivateFolder()) }
    override val ftp = FtpFileSystem(servers, temp)
    override val dav = DavFileSystem(servers, temp)
    override val drive = DriveFileSystem(servers, temp)
    override val vfs = Vfs().register(Location.LOCAL, local).register(Location.SFTP, sftp).register(Location.SMB, smb)
        .register(Location.FTP, ftp).register(Location.DAV, dav).register(Location.GDRIVE, drive)
    override val links = Links(File(data, "devices.json"), scope, local, { volumes.list().map { SharedVolume(it.name, it.location.path) } }, NoRadio, NoWifi, Alone)
    override val devices = PeerFileSystem(links::find).also { vfs.register(Location.PEER, it) }
    override val archives = ArchiveFileSystem(vfs, File(cache, "unpacked"), LinuxArchives).also { vfs.register(Location.ARCHIVE, it) }
    override val packing = Packing(vfs, archives)
    override val trash = XdgTrash(local, trashFolder, mounts)
    override val jobs = Jobs(object : JobsHome { override fun stayOn() {} override fun changed(paths: List<String>) {} }, scope, vfs, trash)
    override val index = HomeIndex(vfs, File(cache, "names"), volumes::roots) { Folders.own.map { it.path } }
    override val thumbnails = DesktopThumbnails(vfs, File(cache, "thumbs")) { it.scheme == Location.PEER && devices.isSlow(it) }
    override val opener = XdgApps()

    /** Everything that can wait until the window is there. */
    fun warmUp() = scope.launch(Dispatchers.IO) {
        index.load()
        SystemLook.refresh()
        thumbnails.trim()
        edits.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86_400_000 }?.forEach { it.delete() }
        index.refresh()
    }
}

private object NoRadio : Radio {
    override val exists get() = false
    override val isOn get() = false
    override val isAllowed get() = false
    override val name: String? get() = null
    override fun nameOf(address: String): String? = null
    override fun listen(): RadioDoor = throw IOException("There is no Bluetooth.")
    override fun connect(address: String): Socket = throw IOException("There is no Bluetooth.")
}

private object NoWifi : PrivateWifi {
    override val isAllowed get() = false
    override val isUp get() = false
    override fun open(): PrivateWifi.Group? = null
    override fun join(name: String, password: String) = false
    override fun leave() {}
}

private object Alone : LinkHome {
    override val name get() = "PC"
    override val system get() = "Linux"
    override fun identity(): Identity = throw IOException("Not yet.")
    override fun stayOn(on: Boolean) {}
    override fun stayAwake() {}
}
