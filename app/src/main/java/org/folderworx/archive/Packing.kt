package org.folderworx.archive

import org.folderworx.ops.Control
import org.folderworx.ops.Failure
import org.folderworx.ops.Outcome
import org.folderworx.ops.Progress
import org.folderworx.ops.Transfer
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotFoundException
import org.folderworx.vfs.Vfs
import org.folderworx.vfs.listAll
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Packing(private val vfs: Vfs, private val archives: ArchiveFileSystem) {
    private fun free(wanted: Location, isDir: Boolean): Location {
        val fs = vfs[wanted]
        if (fs.stat(wanted) == null) return wanted
        return generateSequence(2) { it + 1 }.map { wanted.parent!!.child(Transfer.numbered(wanted.name, it, isDir)) }.first { fs.stat(it) == null }
    }

    /** Unpacks everything into a new folder named after the archive. */
    fun extractAll(archive: Location, to: Location, control: Control): Outcome {
        val dir = free(to.child(ArchiveNames.withoutExtension(archive.name)), true)
        vfs[dir].mkdir(dir)
        val top = archives.index(archive).children["/"].orEmpty()
        return extract(archive, top.associate { it.path to dir.child(it.path.drop(1)) }, control).copy(created = listOf(dir))
    }

    /** Unpacks some files and folders. Nothing already there is replaced; a taken name gets a number. */
    fun extractSome(archive: Location, paths: List<String>, to: Location, control: Control): Outcome {
        val index = archives.index(archive)
        val targets = paths.associateWith { p ->
            val i = index.items[p] ?: throw NotFoundException(Location(Location.ARCHIVE, archive.toString(), p))
            free(to.child(p.substringAfterLast('/')), i.isDir)
        }
        return extract(archive, targets, control).copy(created = targets.values.toList())
    }

    private fun extract(archive: Location, targets: Map<String, Location>, control: Control): Outcome {
        val index = archives.index(archive)
        // The target for a path in the archive, or null when it was not asked for.
        fun target(path: String): Location? {
            var up = path
            while (up.isNotEmpty()) {
                targets[up]?.let { t -> return path.substring(up.length).split('/').filter { it.isNotEmpty() }.fold(t) { l, s -> l.child(s) } }
                up = up.substringBeforeLast('/')
            }
            return null
        }
        val wanted = index.items.values.filter { target(it.path) != null }
        val total = wanted.sumOf { maxOf(0, it.size) }
        val fs = targets.values.firstOrNull()?.let { vfs[it] } ?: return Outcome(0, 0, emptyList(), emptyList(), emptyList())
        targets.values.first().parent?.let { p -> fs.freeSpace(p)?.let { if (it in 0 until total) throw IOException("There is not enough free space for these files.") } }
        val failures = ArrayList<Failure>()
        if (index.unsafe > 0) failures += Failure(archive, "${index.unsafe} entries with unsafe names were left out.")
        val dirs = wanted.filter { it.isDir }.sortedBy { it.path.length }
        for (d in dirs) fs.mkdir(target(d.path)!!)
        var files = 0
        var bytes = 0L
        archives.each(archive, control) { item, stream ->
            val to = target(item.path)
            if (to == null || item.isDir) return@each
            if (item.isLink) {
                failures += Failure(to, "Links in archives are not extracted.")
                return@each
            }
            control.progress(Progress(to.name, files, wanted.size - dirs.size, bytes, total))
            val part = to.parent!!.child(Transfer.partName(to.name))
            try {
                var size = 0L
                fs.output(part).use { out ->
                    val b = ByteArray(1 shl 18)
                    while (true) {
                        control.checkpoint()
                        val n = stream.read(b)
                        if (n < 0) break
                        out.write(b, 0, n)
                        size += n
                        bytes += n
                        control.progress(Progress(to.name, files, wanted.size - dirs.size, bytes, total))
                    }
                }
                if (item.size >= 0 && size != item.size) throw IOException("“${to.name}” is not complete in the archive.")
                if (item.modified > 0) runCatching { fs.setModified(part, item.modified) }
                fs.rename(part, to)
                files++
            } catch (e: ArchiveLocked) {
                runCatching { fs.delete(part, false) }
                throw e
            } catch (e: IOException) {
                runCatching { fs.delete(part, false) }
                failures += Failure(to, e.message ?: "Could not be extracted.")
            } catch (e: Exception) {
                runCatching { fs.delete(part, false) }
                throw e
            }
        }
        for (d in dirs.asReversed()) if (d.modified > 0) runCatching { fs.setModified(target(d.path)!!, d.modified) }
        return Outcome(files, 0, failures, emptyList(), emptyList())
    }

    /** Makes a ZIP file. It gets its name only once it is complete. */
    fun zip(sources: List<Location>, wanted: Location, control: Control): Outcome {
        val target = free(wanted, false)
        val fs = vfs[target]
        val part = target.parent!!.child(Transfer.partName(target.name))
        val failures = ArrayList<Failure>()
        var progress = Progress()
        val all = ArrayList<Pair<Entry, String>>()
        fun gather(e: Entry, name: String) {
            control.checkpoint()
            if (e.location == part) return
            all += e to name
            if (e.isDir && !e.isLink) try {
                vfs[e.location].listAll(e.location).forEach { gather(it, "$name/${it.location.name}") }
            } catch (x: IOException) {
                failures += Failure(e.location, x.message ?: "Could not be read.")
            }
        }
        for (s in sources) gather(vfs.stat(s) ?: throw NotFoundException(s), s.name)
        progress = progress.copy(totalFiles = all.size, totalBytes = all.sumOf { it.first.size })
        try {
            val out = object : FilterOutputStream(fs.output(part)) {
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            }
            ZipOutputStream(out.buffered(1 shl 18)).use { zip ->
                val b = ByteArray(1 shl 18)
                for ((e, name) in all) {
                    control.checkpoint()
                    progress = progress.copy(current = e.location.name)
                    control.progress(progress)
                    val input: InputStream? = if (e.isDir) null else try {
                        vfs[e.location].input(e.location)
                    } catch (x: IOException) {
                        failures += Failure(e.location, x.message ?: "Could not be read.")
                        continue
                    }
                    // Media is compressed already. Trying again only costs time.
                    zip.setLevel(if (e.extension in packed) Deflater.NO_COMPRESSION else Deflater.DEFAULT_COMPRESSION)
                    zip.putNextEntry(ZipEntry(if (e.isDir) "$name/" else name).apply { if (e.modified > 0) time = e.modified })
                    // A file that breaks off halfway would be damaged without a sign, so that stops everything.
                    input?.use {
                        while (true) {
                            control.checkpoint()
                            val n = it.read(b)
                            if (n < 0) break
                            zip.write(b, 0, n)
                            progress = progress.copy(bytes = progress.bytes + n)
                            control.progress(progress)
                        }
                    }
                    zip.closeEntry()
                    progress = progress.copy(files = progress.files + 1)
                }
            }
            fs.rename(part, target)
        } catch (e: Exception) {
            runCatching { fs.delete(part, false) }
            throw e
        }
        return Outcome(progress.files, 0, failures, emptyList(), listOf(target))
    }

    private companion object {
        val packed = setOf("jpg", "jpeg", "png", "webp", "heic", "mp4", "mkv", "webm", "mov", "mp3", "m4a", "ogg", "opus", "flac", "zip", "7z", "rar", "gz", "xz", "bz2", "apk", "docx", "xlsx", "pptx", "epub")
    }
}
