package org.folderworx.desktop

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinDef.DWORD
import org.folderworx.vfs.AccessException
import org.folderworx.vfs.Entry
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.file
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.DosFileAttributes

/** Names as Windows allows them. */
object WindowsNames {
    /** Devices from the time of DOS, which Windows still sees in every folder. */
    private val devices = Regex("(con|prn|aux|nul|conin\\$|conout\\$|com[0-9¹²³]|lpt[0-9¹²³])( *)(\\..*)?", RegexOption.IGNORE_CASE)
    private const val BAD = "<>:\"|?*\\"
    private const val LOOKS = "＜＞：＂｜？＊＼"

    fun isPossible(name: String) = name.none { it < ' ' || it in BAD } && !name.endsWith('.') && !name.endsWith(' ') && !devices.matches(name)

    /** The same name with characters that look alike, where Windows refuses the right ones. */
    fun fitting(name: String): String {
        if (isPossible(name)) return name
        var n = name.map { c -> val i = BAD.indexOf(c); if (i >= 0) LOOKS[i] else if (c < ' ') '␀' + c.code else c }.joinToString("")
        if (n.endsWith('.')) n = n.dropLast(1) + '．'
        if (n.endsWith(' ')) n = n.dropLast(1) + '␠'
        return devices.matchEntire(n)?.let { m -> m.groupValues[1] + "_" + m.groupValues[2] + m.groupValues[3] } ?: n
    }
}

/** Local files with what Windows adds: drives, junctions, marks for hidden and protected files, and names that it refuses. */
class WindowsFileSystem : LocalFileSystem({ "You don’t have permission for “$it”." }) {
    override fun fitting(name: String) = WindowsNames.fitting(name)

    private fun isPossible(l: Location) = l.path.split('/').drop(1).withIndex().all { (i, part) -> part.isEmpty() || i == 0 && Location.startsWithDrive(part) || i > 0 && WindowsNames.isPossible(part) }

    override fun path(l: Location): Path {
        if (l.isRoot) throw AccessException("Choose a drive first.")
        if (!isPossible(l)) throw IOException("“${l.name}” is not a possible name on Windows. It can’t contain \\ : * ? \" < > |, or end in a dot or a space.")
        return try { l.file.toPath() } catch (e: InvalidPathException) { throw IOException("“${l.name}” is not a possible name on Windows.", e) }
    }

    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) {
        if (dir.isRoot) return onBatch(WindowsDrives.letters().map { Entry(Location.local("/$it:"), true) })
        super.list(dir, onBatch)
    }

    override fun stat(location: Location): Entry? = when {
        location.isRoot -> Entry(location, true)
        !isPossible(location) -> null
        else -> super.stat(location)
    }

    override fun entry(location: Location, p: Path): Entry? {
        val own = runCatching { Files.readAttributes(p, DosFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull() ?: return null
        // A drive's own folder is marked as hidden, which means nothing.
        if (p.parent == null) return Entry(location, true, modified = own.lastModifiedTime().toMillis())
        val junction = own.isOther && leadsElsewhere(p)
        // "My Music" and the like, which nobody may look into. They are only there for programs from before 2007.
        if (junction && own.isHidden && own.isSystem) return null
        val a = if (own.isSymbolicLink) runCatching { Files.readAttributes(p, DosFileAttributes::class.java) }.getOrDefault(own) else own
        return Entry(location, a.isDirectory, if (a.isDirectory) 0 else a.size(), a.lastModifiedTime().toMillis(), own.isSymbolicLink || junction, markedHidden = own.isHidden)
    }

    /** Files that are only kept in OneDrive have a special mark, too, but are ordinary files in every other way. */
    private fun leadsElsewhere(p: Path): Boolean {
        val d = Memory(592)
        val h = Kernel32.INSTANCE.FindFirstFile(long(p), d)
        if (h == null || h == WinBase.INVALID_HANDLE_VALUE) return true
        Kernel32.INSTANCE.FindClose(h)
        return d.getInt(36) and 0x20000000 != 0
    }

    override fun isDevice(p: Path) = Files.readAttributes(p, DosFileAttributes::class.java).let { it.isOther && leadsElsewhere(p) }

    override fun move(source: Path, target: Path): Boolean {
        // Java's own way would silently copy to another drive, without any progress.
        if (Kernel32.INSTANCE.MoveFileEx(long(source), long(target), DWORD(0))) return true
        when (Native.getLastError()) {
            5 -> if (Files.exists(source, NOFOLLOW_LINKS)) throw AccessException("“${source.fileName}” can’t be moved or renamed. You may not have permission, or something in it is open in a program.")
            32, 33 -> throw AccessException("“${source.fileName}” is open in a program.")
        }
        return false
    }

    override fun delete(location: Location, isDir: Boolean) {
        val p = path(location)
        try {
            super.delete(location, isDir)
        } catch (e: AccessException) {
            // Windows protects files marked as read-only even from being deleted. Explorer takes that mark away, too.
            val marked = runCatching { Files.readAttributes(p, DosFileAttributes::class.java, NOFOLLOW_LINKS).isReadOnly }.getOrDefault(false)
            if (!marked) throw e
            try { Files.setAttribute(p, "dos:readonly", false, NOFOLLOW_LINKS) } catch (_: AccessDeniedException) { throw e }
            super.delete(location, isDir)
        }
    }

    override fun copyRights(from: Location, to: Location) {
        // Who may use a file follows from its folder, as with Explorer.
        val a = Files.readAttributes(path(from), DosFileAttributes::class.java)
        if (a.isHidden) Files.setAttribute(path(to), "dos:hidden", true)
    }

    companion object {
        /** Without this, Windows gives up on paths of more than 260 characters. */
        fun long(p: Path): String = p.toAbsolutePath().toString().let { if (it.length < 240 || it.startsWith("\\\\?\\")) it else if (it.startsWith("\\\\")) "\\\\?\\UNC\\" + it.drop(2) else "\\\\?\\$it" }
    }
}
