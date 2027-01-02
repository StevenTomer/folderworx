package org.folderworx.desktop

import org.folderworx.net.Vault
import org.folderworx.ui.Library
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import java.io.File
import java.net.InetAddress

class LinuxPc(private val trashFolder: File = File(Folders.dataHome, "Trash"), private val mounts: () -> List<Mount> = { Mount.all() }) : Pc {
    override val name get() = "Linux"
    override val computer by lazy {
        // The name people gave their computer, or else the one it has in the network.
        runCatching { File("/etc/machine-info").readLines().firstOrNull { it.startsWith("PRETTY_HOSTNAME=") }?.substringAfter('=')?.trim('"')?.ifBlank { null } }.getOrNull()
            ?: runCatching { File("/etc/hostname").readText().trim().ifBlank { null } }.getOrNull() ?: runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("PC")
    }
    override val libraries = listOf(
        Library("dbus-java", "Talks to the desktop, © David M. and others", "MIT", "https://github.com/hypfvieh/dbus-java"),
        Library("junixsocket", "Connects to the desktop, © Christian Kohlschütter", "Apache-2.0", "https://github.com/kohlschutter/junixsocket"),
    )
    override val archives get() = NativeArchives
    override val painter get() = LinuxPainter
    override val own: List<Location> by lazy {
        val named = runCatching { File(Folders.configHome, "user-dirs.dirs").readLines() }.getOrDefault(emptyList())
            .mapNotNull { Regex("""^XDG_(\w+)_DIR="(.*)"""").find(it)?.destructured?.let { (k, v) -> k to v.replace("\$HOME", Folders.home) } }.toMap()
        listOf("DOWNLOAD" to "Downloads", "DOCUMENTS" to "Documents", "PICTURES" to "Pictures", "MUSIC" to "Music", "VIDEOS" to "Videos", "DESKTOP" to "Desktop")
            .map { (k, plain) -> File(named[k] ?: "${Folders.home}/$plain") }.filter { it.isDirectory && it.path != Folders.home }.map { Location.local(it.path) }.distinct()
    }

    override fun files() = LinuxFileSystem(mounts)
    override fun volumes(home: String) = LinuxVolumes(home, mounts)
    override fun trash(files: LocalFileSystem) = XdgTrash(files, trashFolder, mounts)
    override fun vault(data: File, asks: Boolean): Vault = DesktopVault(if (asks) Keyring() else Keyring { throw java.io.IOException("no") }, File(data, "key"))
    override fun radio(data: File, welcome: (address: String) -> Boolean) = LinuxRadio(File(data, "bluetooth"), welcome)
    override fun wifi(ask: (network: String, device: String) -> Boolean) = LinuxWifi(ask)
    override fun opener() = XdgApps()
    override fun isShared(path: String) = Mount.of(path)?.isPretend != true
    override fun typeOf(extension: String) = XdgTypes.of(extension)
    override fun isDark() = LinuxLook.isDark()
    /** Java's way to do that only works on some desktops. */
    override fun browse(address: String) = listOf(listOf("xdg-open"), listOf("gio", "open")).any { c -> DesktopApp.find(c[0]) != null && XdgApps.run(c + address) }
    override fun tell(title: String, text: String) = Notice.show(title, text)
}
