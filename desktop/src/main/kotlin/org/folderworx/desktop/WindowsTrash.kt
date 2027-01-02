package org.folderworx.desktop

import com.sun.jna.Function
import com.sun.security.auth.module.NTSystem
import org.folderworx.ops.Transfer
import org.folderworx.ops.Trash
import org.folderworx.ops.Trashed
import org.folderworx.vfs.Location
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.file
import org.folderworx.vfs.shownPath
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.SecureRandom

/**
 * The Recycle Bin. Each drive has one, with a folder for each person. What is called "$Rxxxxxx.txt" in there
 * is the file, and "$Ixxxxxx.txt" says where it was.
 */
class WindowsTrash(private val fs: LocalFileSystem, private val user: String = NTSystem().userSID, private val drives: () -> List<Char> = { WindowsDrives.letters().filter { WindowsDrives.type(it) == WindowsDrives.FIXED } }) : Trash {
    private fun bin(drive: Char) = File("$drive:\\\$Recycle.Bin", user)
    private fun driveOf(l: Location) = l.path.getOrNull(1)?.uppercaseChar()

    /** As in Explorer, there is none for USB sticks and network drives. */
    override fun covers(l: Location) = l.isLocal && l.path.count { it == '/' } > 1 && !l.path.drop(3).startsWith("/\$Recycle.Bin", true) && driveOf(l) in drives()

    private fun make(drive: Char): File {
        val b = bin(drive)
        if (b.isDirectory) return b
        try {
            val top = b.parentFile.toPath()
            if (!Files.isDirectory(top)) { Files.createDirectory(top); mark(top.toFile()) }
            Files.createDirectory(b.toPath())
            mark(b)
            // What makes Windows show it as the bin.
            File(b, "desktop.ini").apply { writeText("[.ShellClassInfo]\r\nCLSID={645FF040-5081-101B-9F08-00AA002F954E}\r\nLocalizedResourceName=@%SystemRoot%\\system32\\shell32.dll,-8964\r\n"); mark(this) }
        } catch (e: IOException) {
            throw IOException("The Recycle Bin of this drive can’t be used.", e)
        }
        return b
    }
    private fun mark(f: File) { for (m in listOf("hidden", "system")) runCatching { Files.setAttribute(f.toPath(), "dos:$m", true) } }

    override fun put(l: Location): Trashed {
        val entry = fs.stat(l) ?: throw IOException("“${l.name}” is not there any more.")
        if (!covers(l)) throw IOException("There is no Recycle Bin for this place.")
        val b = make(driveOf(l)!!)
        val end = if (entry.isDir) "" else l.name.substringAfterLast('.', "").let { if (it.isEmpty() || it.length > 60) "" else ".$it" }
        val now = System.currentTimeMillis()
        val note = Note(shownPath(l.path), now, if (entry.isDir) sizeOf(l.file) else entry.size).bytes()
        while (true) {
            val id = String(CharArray(6) { LETTERS[random.nextInt(LETTERS.length)] }) + end
            val info = File(b, "\$I$id")
            val kept = File(b, "\$R$id")
            if (kept.exists()) continue
            // Making the note first claims the name.
            try { Files.write(info.toPath(), note, CREATE_NEW, WRITE) } catch (_: FileAlreadyExistsException) { continue }
            try {
                val to = Location.local(kept.path)
                fs.rename(l, to)
                changed()
                return Trashed(info.path, l, now, entry.copy(location = to), info)
            } catch (e: IOException) {
                info.delete()
                throw e
            }
        }
    }

    /** Only shown in Explorer, so a folder that takes long to add up just counts for what was seen by then. */
    private fun sizeOf(f: File): Long {
        val end = System.nanoTime() + 300_000_000
        var n = 0L
        runCatching {
            Files.walkFileTree(f.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun visitFile(p: java.nio.file.Path, a: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult { n += a.size(); return if (System.nanoTime() > end) java.nio.file.FileVisitResult.TERMINATE else java.nio.file.FileVisitResult.CONTINUE }
                override fun visitFileFailed(p: java.nio.file.Path, e: IOException) = java.nio.file.FileVisitResult.CONTINUE
                override fun preVisitDirectory(p: java.nio.file.Path, a: java.nio.file.attribute.BasicFileAttributes) = if (a.isOther) java.nio.file.FileVisitResult.SKIP_SUBTREE else java.nio.file.FileVisitResult.CONTINUE
            })
        }
        return n
    }

    override fun list(): List<Trashed> = drives().flatMap { d -> bin(d).listFiles { f -> f.name.startsWith("\$I") }.orEmpty().toList() }.mapNotNull { info ->
        runCatching {
            val n = Note.read(info.readBytes()) ?: return@mapNotNull null
            val kept = fs.stat(Location.local(File(info.parentFile, "\$R" + info.name.drop(2)).path)) ?: return@mapNotNull null
            Trashed(info.path, Location.local(n.path), n.at, kept, info)
        }.getOrNull()
    }.sortedByDescending { it.deletedAt }

    override fun restore(t: Trashed): Location {
        val folder = t.original.parent!!
        folder.file.mkdirs()
        var target = t.original
        var n = 2
        while (fs.stat(target) != null) target = folder.child(Transfer.numbered(t.original.name, n++, t.entry.isDir))
        fs.rename(t.entry.location, target)
        tidy(t)
        return target
    }

    override fun tidy(t: Trashed) { if (fs.stat(t.entry.location) == null) { t.holder.delete(); changed() } }

    /** So that the bin on the desktop looks empty or full. */
    private fun changed() { runCatching { Function.getFunction("shell32", "SHUpdateRecycleBinIcon", Function.ALT_CONVENTION).invokeInt(emptyArray()) } }

    /** What Windows writes about a deleted file, in the form it has had since Windows 10. */
    class Note(val path: String, val at: Long, val size: Long) {
        fun bytes(): ByteArray = ByteBuffer.allocate(28 + (path.length + 1) * 2).order(ByteOrder.LITTLE_ENDIAN).putLong(2).putLong(size).putLong((at + SINCE_1601) * 10_000).putInt(path.length + 1).put(path.toByteArray(Charsets.UTF_16LE)).putShort(0).array()

        companion object {
            private const val SINCE_1601 = 11_644_473_600_000
            fun read(b: ByteArray): Note? {
                val i = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
                val version = i.getLong()
                val size = i.getLong()
                val at = i.getLong() / 10_000 - SINCE_1601
                val length = when (version) { 1L -> 260; 2L -> i.getInt(); else -> return null }
                val p = String(b, i.position(), minOf(length * 2, i.remaining()), Charsets.UTF_16LE).substringBefore('\u0000')
                // "\\?\C:\..." for very long ones.
                return Note(p.removePrefix("\\\\?\\"), at, size)
            }
        }
    }

    private companion object {
        const val LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val random = SecureRandom()
    }
}
