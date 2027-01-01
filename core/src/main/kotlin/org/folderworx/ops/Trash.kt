package org.folderworx.ops

import org.folderworx.vfs.Entry
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import java.io.File
import java.io.IOException
import java.util.Properties
import java.util.UUID

data class Trashed(val id: String, val original: Location, val deletedAt: Long, val entry: Entry, private val holder: File) {
    internal val dir get() = holder
}

/**
 * Deleted local files wait in a hidden folder on the same volume, so deleting is instant and
 * can be undone. Each item has its own folder holding the file and a note of where it was.
 */
class Trash(private val fs: LocalFileSystem, private val volumeRoots: () -> List<String>) {
    private fun rootOf(path: String) = volumeRoots().filter { path == it || path.startsWith("$it/") }.maxByOrNull { it.length }

    fun covers(l: Location) = l.isLocal && rootOf(l.path).let { it != null && it != l.path } && "/$DIR" !in l.path

    fun put(l: Location): Trashed {
        val entry = fs.stat(l) ?: throw IOException("“${l.name}” is not there any more.")
        val bin = File(rootOf(l.path) ?: throw IOException("There is no trash for this place."), DIR)
        if (!bin.isDirectory && !bin.mkdirs()) throw IOException("Could not create the trash folder.")
        File(bin, ".nomedia").createNewFile()
        val holder = File(bin, UUID.randomUUID().toString())
        val now = System.currentTimeMillis()
        val content = File(holder, "content")
        if (!content.mkdirs()) throw IOException("Could not use the trash folder.")
        val note = Properties().apply {
            setProperty("path", l.path)
            setProperty("deleted", now.toString())
        }
        try {
            // The note goes first: a crash can leave a note without a file, never a file without a note.
            File(holder, NOTE).outputStream().use { note.store(it, null) }
            val kept = Location.local(content.path).child(l.name)
            fs.rename(l, kept)
            return Trashed(holder.name, l, now, entry.copy(location = kept), holder)
        } catch (e: IOException) {
            File(holder, NOTE).delete()
            content.delete()
            holder.delete()
            throw e
        }
    }

    fun list(): List<Trashed> = volumeRoots().flatMap { root ->
        File(root, DIR).listFiles().orEmpty().mapNotNull(::read)
    }.sortedByDescending { it.deletedAt }

    private fun read(holder: File): Trashed? = runCatching {
        val note = Properties().apply { File(holder, NOTE).inputStream().use(::load) }
        val file = File(holder, "content").listFiles()?.singleOrNull() ?: return null
        val entry = fs.stat(Location.local(file.path)) ?: return null
        Trashed(holder.name, Location.local(note.getProperty("path")), note.getProperty("deleted").toLong(), entry, holder)
    }.getOrNull()

    /** Puts it back where it was, under a new name if that one has been taken since. */
    fun restore(t: Trashed): Location {
        val folder = t.original.parent!!
        File(folder.path).mkdirs()
        var target = t.original
        var n = 2
        while (fs.stat(target) != null) target = folder.child(Transfer.numbered(t.original.name, n++, t.entry.isDir))
        fs.rename(t.entry.location, target)
        tidy(t)
        return target
    }

    /** Removes the empty holder after its content has been restored or deleted. */
    fun tidy(t: Trashed) {
        val content = File(t.dir, "content")
        if (content.exists() && !content.delete()) return
        File(t.dir, NOTE).delete()
        t.dir.delete()
    }

    companion object {
        const val DIR = ".FolderWorX-Trash"
        private const val NOTE = "info"
    }
}
