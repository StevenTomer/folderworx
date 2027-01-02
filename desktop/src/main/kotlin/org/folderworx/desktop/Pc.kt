package org.folderworx.desktop

import org.folderworx.archive.ArchiveLibrary
import org.folderworx.data.Volumes
import org.folderworx.link.PrivateWifi
import org.folderworx.link.Radio
import org.folderworx.link.SharedVolume
import org.folderworx.net.Vault
import org.folderworx.ops.Trash
import org.folderworx.ui.Library
import org.folderworx.ui.Opener
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.jetbrains.skia.Image
import java.io.File

interface PcVolumes : Volumes {
    /** What other devices see: everything, by its name here. */
    fun shared(): List<SharedVolume>
}

class Near(val name: String, val address: String)

interface PcRadio : Radio {
    /** Looks again whether there is Bluetooth and whether it is on. Away from the screen's thread. */
    fun refresh()
    /** Looks around for [seconds]. */
    fun search(seconds: Int, found: (List<Near>) -> Unit)
    /** Whether others can see this computer. */
    fun show(on: Boolean)
}

interface PcWifi : PrivateWifi {
    /** If the app was ended while on a private network, this takes care of what is left of it. */
    fun cleanUp()
}

interface PcOpener : Opener {
    fun has(id: String): Boolean
    /** False if the program is gone or does not start. */
    fun start(id: String, path: String): Boolean
}

/** Pictures of files that this app can't draw itself. */
interface Painter {
    val documents: Set<String>
    /** [folder] is for files that are needed on the way. */
    fun draw(path: String, modified: Long, px: Int, folder: File): Image?
}

/** What is different from one system to the other. */
interface Pc {
    val name: String
    /** The name that people gave their computer. */
    val computer: String
    val libraries: List<Library>
    val archives: ArchiveLibrary
    val painter: Painter
    /** Downloads, Documents and so on, wherever they are here. */
    val own: List<Location>

    fun files(): LocalFileSystem
    fun volumes(home: String): PcVolumes
    fun trash(files: LocalFileSystem): Trash
    /** Without [asks], the system's own password store is left alone. */
    fun vault(data: File, asks: Boolean): Vault
    fun radio(data: File, welcome: (address: String) -> Boolean): PcRadio
    fun wifi(ask: (network: String, device: String) -> Boolean): PcWifi
    fun opener(): PcOpener
    /** Whether other devices may use this folder at all. */
    fun isShared(path: String): Boolean
    fun typeOf(extension: String): String?
    fun isDark(): Boolean
    /** Opens a page in the browser. */
    fun browse(address: String): Boolean
    /** A message for what matters while another program is in front. */
    fun tell(title: String, text: String)

    companion object { val here: Pc by lazy { if (Location.isWindows) WindowsPc() else LinuxPc() } }
}
