package org.folderworx.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.W32APIOptions
import org.folderworx.data.Volume
import org.folderworx.link.SharedVolume
import org.folderworx.vfs.Location
import org.folderworx.vfs.file
import org.folderworx.vfs.localFile
import java.io.File
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

@Suppress("FunctionName")
private interface Mpr : Library {
    fun WNetGetConnection(local: String, remote: CharArray, size: IntByReference): Int
    companion object { val it: Mpr by lazy { Native.load("mpr", Mpr::class.java, W32APIOptions.UNICODE_OPTIONS) } }
}

object WindowsDrives {
    const val REMOVABLE = 2; const val FIXED = 3; const val REMOTE = 4; const val DISC = 5
    init { Kernel32.INSTANCE.SetErrorMode(0x8001) } // No windows that ask for a disc.

    fun letters(): List<Char> = File.listRoots().orEmpty().mapNotNull { it.path.firstOrNull()?.uppercaseChar() }.filter { it in 'A'..'Z' }
    fun type(letter: Char) = Kernel32.INSTANCE.GetDriveType("$letter:\\")
    /** Null if nothing is in the drive, or if it is locked. */
    fun label(letter: Char): String? {
        val b = CharArray(261)
        return if (Kernel32.INSTANCE.GetVolumeInformation("$letter:\\", b, b.size, null, null, null, null, 0)) Native.toString(b) else null
    }
    /** What a drive letter on the network stands for, such as "\\nas\media". */
    fun share(letter: Char): String? {
        val b = CharArray(1024)
        return if (runCatching { Mpr.it.WNetGetConnection("$letter:", b, IntByReference(b.size)) }.getOrDefault(-1) == 0) Native.toString(b) else null
    }
}

/** The person's own folder and all drives. */
class WindowsVolumes(private val home: String = Folders.home) : PcVolumes {
    private val space = ConcurrentHashMap<Char, Pair<Long, Long>>()
    private val asking = Executors.newCachedThreadPool { Thread(it, "free space").apply { isDaemon = true } }
    private class Drive(val letter: Char, val type: Int, val name: String)

    private fun drives(): List<Drive> = WindowsDrives.letters().mapNotNull { c ->
        val type = WindowsDrives.type(c)
        val name = when (type) {
            WindowsDrives.REMOTE -> WindowsDrives.share(c)?.substringAfterLast('\\') ?: "Network"
            // A card reader without a card is of no use to anyone.
            WindowsDrives.REMOVABLE, WindowsDrives.DISC -> (WindowsDrives.label(c) ?: return@mapNotNull null).ifBlank { if (type == WindowsDrives.DISC) "Disc" else "USB drive" }
            else -> WindowsDrives.label(c)?.ifBlank { null } ?: "Disk"
        }
        Drive(c, type, "${name.replace('/', '-')} ($c:)")
    }

    private fun space(d: Drive): Pair<Long, Long> {
        val ask = { File("${d.letter}:\\").let { it.totalSpace to it.usableSpace }.also { space[d.letter] = it } }
        // A server that is gone can take long to say so.
        if (d.type != WindowsDrives.REMOTE) return ask()
        asking.execute { ask() }
        return space[d.letter] ?: (0L to 0L)
    }

    private val system = home.firstOrNull()?.uppercaseChar() ?: 'C'
    override fun list(): List<Volume> {
        val all = drives()
        val mine = all.find { it.letter == system }?.let(::space) ?: (0L to 0L)
        others = all.filter { it.letter != system && it.type == WindowsDrives.FIXED }.map { "/${it.letter}:" }
        return (listOf(Volume("Home", internal, false, mine.first, mine.second)) +
            all.map { d -> val (total, free) = space(d); Volume(d.name, Location.local("/${d.letter}:"), d.type == WindowsDrives.REMOVABLE || d.type == WindowsDrives.DISC, total, free) }).also { cached = it }
    }

    @Volatile private var cached: List<Volume>? = null
    @Volatile private var others: List<String> = emptyList()
    private fun known() = cached ?: list()

    /** The names have the drive's letter in them, so there are no two alike. */
    override fun shared() = known().map { SharedVolume(it.name, it.location.path) }

    /** Searched when nothing else is asked for. The rest of the system's drive belongs to Windows and the programs. */
    override fun roots() = known().let { listOf(internal.path) + others }
    override fun volumeOf(l: Location) = if (!l.isLocal) null else known().filter { it.location.contains(l) }.maxByOrNull { it.location.path.length }
    override val internal = Location.local(home)

    override fun real(l: Location): Location {
        if (!l.isLocal || l.isRoot) return l
        if (l.path == "/~" || l.path.startsWith("/~/")) return Location.local(home + l.path.drop(2))
        // "c:\users" works as well, but is the same place as "C:\Users".
        return runCatching { Location.local(l.file.toPath().toRealPath(NOFOLLOW_LINKS).toString()) }.getOrDefault(l)
    }
}
