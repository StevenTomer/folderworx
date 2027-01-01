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
import org.folderworx.link.Links
import org.folderworx.link.PeerFileSystem
import org.folderworx.net.DavFileSystem
import org.folderworx.net.DriveFileSystem
import org.folderworx.net.FtpFileSystem
import org.folderworx.net.ServerStore
import org.folderworx.net.SftpFileSystem
import org.folderworx.net.SmbFileSystem
import org.folderworx.ops.Borrowed
import org.folderworx.ops.Clash
import org.folderworx.ops.Jobs
import org.folderworx.ops.Settle
import org.folderworx.ops.JobsHome
import org.folderworx.ui.Platform
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import java.io.File

/** App-wide objects on a PC. */
class DesktopGraph(override val platform: Platform = DesktopPlatform(), home: String = Folders.home, config: File = Folders.config, data: File = Folders.data, cache: File = Folders.cache, trashFolder: File = File(Folders.dataHome, "Trash"), mounts: () -> List<Mount> = { Mount.all() }, connects: Boolean = true) : AppGraph {
    init {
        Mime.system = XdgTypes::of
        listOf(config, data, cache).forEach { it.makePrivateFolder() }
    }

    val configFolder = config
    override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override val settings = Settings(PreferenceDataStoreFactory.create { File(config, "settings.preferences_pb") }) { Folders.own }
    override val prefs = settings.prefs.stateIn(scope, SharingStarted.Eagerly, null)
    override val volumes = LinuxVolumes(home, mounts)
    private val local = LinuxFileSystem(mounts)
    private val vault = DesktopVault(if (connects) Keyring() else Keyring { throw java.io.IOException("no") }, File(data, "key"))
    override val servers = ServerStore(data, vault)
    override val sftp = SftpFileSystem(servers)
    override val smb = SmbFileSystem(servers)
    private val edits = File(cache, "edits")
    private val temp = { File.createTempFile("edit", null, edits.makePrivateFolder()) }
    override val ftp = FtpFileSystem(servers, temp)
    override val dav = DavFileSystem(servers, temp)
    override val drive = DriveFileSystem(servers, temp)
    override val vfs = Vfs().register(Location.LOCAL, local).register(Location.SFTP, sftp).register(Location.SMB, smb)
        .register(Location.FTP, ftp).register(Location.DAV, dav).register(Location.GDRIVE, drive)
    val radio: LinuxRadio = LinuxRadio(File(data, "bluetooth")) { address -> links.expecting || links.known.value.any { it.address.equals(address, true) } }
    private val lan = if (connects) DesktopLan().also { (platform as? DesktopPlatform)?.lan = it } else null
    private val linkHome = DesktopLinkHome(File(data, "identity"), vault)
    val keepsRunning get() = linkHome.staysOn
    /** "May I leave this Wi-Fi network for a while?" */
    class LeaveQuestion(val network: String, val device: String) { val answer = java.util.concurrent.CompletableFuture<Boolean>() }
    val leaveQuestion = kotlinx.coroutines.flow.MutableStateFlow<LeaveQuestion?>(null)
    private fun askToLeave(network: String, device: String): Boolean {
        prefs.value?.leavesWifi?.let { return it }
        val q = LeaveQuestion(network, device)
        if (!leaveQuestion.compareAndSet(null, q)) return false
        return try { q.answer.get(90, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) { false } finally { leaveQuestion.value = null }
    }
    val wifi = LinuxWifi(::askToLeave)
    private fun isPretend(path: String) = Mount.of(path)?.isPretend == true
    override val links = Links(File(data, "devices.json"), scope, local, { volumes.shared() }, radio, wifi, linkHome, lan) { !isPretend(it) }
    override val devices = PeerFileSystem(links::find).also { vfs.register(Location.PEER, it) }
    override val archives = ArchiveFileSystem(vfs, File(cache, "unpacked"), LinuxArchives).also { vfs.register(Location.ARCHIVE, it) }
    override val packing = Packing(vfs, archives)
    override val trash = XdgTrash(local, trashFolder, mounts)
    override val jobs = Jobs(object : JobsHome { override fun stayOn() {} override fun changed(paths: List<String>) {} }, scope, vfs, trash)
    /** What to do with changes to a file that somebody else has changed on the server, too. */
    class SaveQuestion(val clash: Clash) { val answer = java.util.concurrent.CompletableFuture<Settle>() }
    val saveQuestion = kotlinx.coroutines.flow.MutableStateFlow<SaveQuestion?>(null)
    /** Not in the cache, as it may hold changes that are nowhere else. */
    val borrowed = Borrowed(File(data, "open").makePrivateFolder(), vfs, jobs, { File(Folders.own.firstOrNull()?.path ?: home) }, { name, why -> Notice.show("“$name” is not saved on the server yet", "$why Your changes are safe on this computer. Open FolderWorX to try again.") }) { clash ->
        // One after the other.
        synchronized(saveQuestion) {
            val q = SaveQuestion(clash)
            saveQuestion.value = q
            try { q.answer.get() } finally { saveQuestion.value = null }
        }
    }
    private val handed = Handed(File(cache, "handed"), vfs, jobs).also { (platform as? DesktopPlatform)?.fetch = it::fetch }
    override val index = HomeIndex(vfs, File(cache, "names"), volumes::roots) { Folders.own.map { it.path } }
    override val thumbnails = DesktopThumbnails(vfs, File(cache, "thumbs")) { it.scheme == Location.PEER && devices.isSlow(it) }
    override val opener = XdgApps()

    /** The last thing before the app ends: the network goes back to what it was. */
    fun close() { runCatching { wifi.leave() } }

    /** Everything that can wait until the window is there. Nothing waits for anything else, as a missing system service can take half a minute to say so. */
    fun warmUp() {
        fun start(what: () -> Unit) = scope.launch(Dispatchers.IO) { runCatching(what) }
        start { lan?.warmUp(); links.refresh() }
        start { handed.tidy() }
        start { vault.isPlain }
        start { borrowed.load(); while (true) { Thread.sleep(1000); borrowed.look() } }
        start { radio.refresh() }
        start { wifi.cleanUp() }
        start { SystemLook.refresh() }
        start { thumbnails.trim() }
        start { edits.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86_400_000 }?.forEach { it.delete() } }
        start { index.load(); index.refresh() }
    }
}
