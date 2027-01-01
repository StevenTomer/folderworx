package org.folderworx.desktop

import org.folderworx.ops.Transfer
import org.folderworx.ops.Trash
import org.folderworx.ops.Trashed
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** The same trash that the desktop's own file manager uses, following the freedesktop.org trash rules, version 1.0. */
class XdgTrash(
    private val fs: LocalFileSystem, private val homeTrash: File = File(Folders.dataHome, "Trash"),
    private val mounts: () -> List<Mount> = { Mount.all() }, private val uid: Int = userId(),
) : Trash {
    /** [top] is null for the trash in the home folder, whose notes hold whole paths. */
    private class Bin(val dir: File, val top: String?) { val files = File(dir, "files"); val info = File(dir, "info") }

    private val home = Bin(homeTrash, null)
    private fun mount(path: String, all: List<Mount>) = Mount.of(path, all)?.path ?: "/"
    private fun homeMount(all: List<Mount>) = mount(generateSequence(homeTrash) { it.parentFile }.first { it.exists() }.canonicalPath, all)

    /** Everyone's ".Trash" only counts if it is a real folder that others can't empty. */
    private fun common(top: String) = File(top, ".Trash").let { d ->
        Bin(File(d, "$uid"), top).takeIf { runCatching { Files.isDirectory(d.toPath(), NOFOLLOW_LINKS) && Files.getAttribute(d.toPath(), "unix:mode", NOFOLLOW_LINKS) as Int and 0b001_000_000_000 != 0 }.getOrDefault(false) }
    }
    private fun private(top: String) = Bin(File(top, ".Trash-$uid"), top)

    private fun binFor(path: String): Bin? {
        val all = mounts()
        // Of a link itself, not of what it leads to.
        val real = File(File(path).parentFile?.canonicalFile ?: return null, File(path).name).path
        val top = mount(real, all)
        if (real == top) return null
        if (top == homeMount(all)) return home
        if (all.none { it.path == top && it.writable && !it.isPretend }) return null
        return common(top)?.takeIf { it.dir.isDirectory || File(top, ".Trash").canWrite() } ?: private(top).takeIf { it.dir.isDirectory || File(top).canWrite() }
    }

    private fun isTrash(path: String) = path == homeTrash.path || path.startsWith(homeTrash.path + "/") || Regex("/\\.Trash(-\\d+)?(/|$)").containsMatchIn(path)
    override fun covers(l: Location) = l.isLocal && !l.isRoot && !isTrash(l.path) && runCatching { binFor(l.path) != null }.getOrDefault(false)

    override fun put(l: Location): Trashed {
        val entry = fs.stat(l) ?: throw IOException("“${l.name}” is not there any more.")
        val bin = binFor(l.path) ?: throw IOException("There is no trash for this place.")
        for (d in listOf(bin.files, bin.info)) if (!d.isDirectory) {
            if (!d.mkdirs()) throw IOException("Could not create the trash folder.")
            for (x in listOf(d, bin.dir)) runCatching { Files.setPosixFilePermissions(x.toPath(), PosixFilePermissions.fromString("rwx------")) }
        }
        val noted = bin.top?.let { top -> File(l.path).let { File(it.parentFile.canonicalFile, it.name).path }.removePrefix(top).trimStart('/') } ?: l.path
        val now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS)
        val note = "[Trash Info]\nPath=${noted.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }}\nDeletionDate=$now\n"
        // Making the note first claims the name, also against other programs.
        var n = 1
        while (true) {
            val name = if (n == 1) l.name else Transfer.numbered(l.name, n, entry.isDir)
            n++
            val info = File(bin.info, "$name.trashinfo")
            val kept = File(bin.files, name)
            if (Files.exists(kept.toPath(), NOFOLLOW_LINKS)) continue
            try { Files.write(info.toPath(), note.toByteArray(), CREATE_NEW, WRITE) } catch (_: FileAlreadyExistsException) { continue }
            try {
                val to = Location.local(kept.path)
                fs.rename(l, to)
                return Trashed(info.path, l, now.millis(), entry.copy(location = to), info)
            } catch (e: IOException) {
                info.delete()
                throw e
            }
        }
    }

    private fun LocalDateTime.millis() = atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun bins(): List<Bin> = listOf(home) + mounts().filter { !it.isPretend && !it.isNetwork }.map { it.path }.distinct().flatMap { listOfNotNull(common(it), private(it)) }

    override fun list(): List<Trashed> = bins().filter { it.info.isDirectory }.flatMap { b -> b.info.listFiles().orEmpty().mapNotNull { read(b, it) } }.sortedByDescending { it.deletedAt }

    private fun read(b: Bin, info: File): Trashed? = runCatching {
        if (!info.name.endsWith(".trashinfo")) return null
        val lines = info.readLines()
        // A plus sign is only a plus sign here.
        val path = URLDecoder.decode(lines.first { it.startsWith("Path=") }.substring(5).replace("+", "%2B"), "UTF-8")
        val at = lines.find { it.startsWith("DeletionDate=") }?.let { runCatching { LocalDateTime.parse(it.substringAfter('=')).millis() }.getOrNull() } ?: info.lastModified()
        val kept = fs.stat(Location.local(File(b.files, info.name.removeSuffix(".trashinfo")).path)) ?: return null
        Trashed(info.path, Location.local(if (path.startsWith("/")) path else "${b.top}/$path"), at, kept, info)
    }.getOrNull()

    override fun restore(t: Trashed): Location {
        val folder = t.original.parent!!
        File(folder.path).mkdirs()
        var target = t.original
        var n = 2
        while (fs.stat(target) != null) target = folder.child(Transfer.numbered(t.original.name, n++, t.entry.isDir))
        fs.rename(t.entry.location, target)
        tidy(t)
        return target
    }

    override fun tidy(t: Trashed) { if (fs.stat(t.entry.location) == null) t.holder.delete() }

    companion object {
        fun userId() = runCatching { Files.getAttribute(File("/proc/self").toPath(), "unix:uid") as Int }.getOrDefault(0)
    }
}
