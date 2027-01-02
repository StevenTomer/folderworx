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
        val dir = free(to.child(vfs[to].fitting(ArchiveNames.withoutExtension(archive.name))), true)
        vfs[dir].mkdir(dir)
        val top = archives.index(archive).children["/"].orEmpty()
        return extract(archive, top.associate { it.path to dir.child(vfs[dir].fitting(it.path.drop(1))) }, control).copy(created = listOf(dir))
    }

    /** Unpacks some files and folders. Nothing already there is replaced; a taken name gets a number. */
    fun extractSome(archive: Location, paths: List<String>, to: Location, control: Control): Outcome {
        val index = archives.index(archive)
        val targets = paths.associateWith { p ->
            val i = index.items[p] ?: throw NotFoundException(Location(Location.ARCHIVE, archive.toString(), p))
            free(to.child(vfs[to].fitting(p.substringAfterLast('/'))), i.isDir)
        }
        return extract(archive, targets, control).copy(created = targets.values.toList())
    }

    private fun extract(archive: Location, targets: Map<String, Location>, control: Control): Outcome {
        val index = archives.index(archive)
        // The target for a path in the archive, or null when it was not asked for.
        fun target(path: String): Location? {
            var up = path
            while (up.isNotEmpty()) {
                targets[up]?.let { t -> return path.substring(up.length).split('/').filter { it.isNotEmpty() }.fold(t) { l, s -> l.child(vfs[t].fitting(s)) } }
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
        // "Files" and "files" are one folder where case makes no difference.
        for (d in dirs) target(d.path)!!.let { t -> if (fs.stat(t)?.isDir != true) fs.mkdir(t) }
        var files = 0
        var bytes = 0L
        val links = ArrayList<ArchiveItem>()
        val twins = ArrayList<ArchiveItem>()
        archives.each(archive, control) { item, stream ->
            val to = target(item.path)
            if (to == null || item.isDir) return@each
            if (item.isLink) {
                links += item
                return@each
            }
            if (item.sameAs != null) {
                twins += item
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
                if (item.isProgram) runCatching { fs.makeProgram(part) }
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
        for (item in twins) {
            control.checkpoint()
            val to = target(item.path)!!
            val part = to.parent!!.child(Transfer.partName(to.name))
            try {
                // The first one is unpacked already, unless it was not asked for.
                val first = target(item.sameAs!!)?.takeIf { fs.stat(it)?.size == item.size }
                (if (first != null) fs.input(first) else archives.input(Location(Location.ARCHIVE, archive.toString(), item.path))).use { i ->
                    fs.output(part).use { out ->
                        val b = ByteArray(1 shl 18)
                        while (true) { control.checkpoint(); val n = i.read(b); if (n < 0) break; out.write(b, 0, n); bytes += n }
                    }
                }
                if (item.isProgram) runCatching { fs.makeProgram(part) }
                if (item.modified > 0) runCatching { fs.setModified(part, item.modified) }
                fs.rename(part, to)
                files++
            } catch (e: Exception) {
                runCatching { fs.delete(part, false) }
                if (e !is IOException || e is ArchiveLocked) throw e
                failures += Failure(to, e.message ?: "Could not be extracted.")
            }
        }
        // Last of all, so that nothing is ever written through a link.
        for (item in links) {
            val to = target(item.path)!!
            try {
                if (!fs.linksAsLinks) throw IOException("Links in archives are not extracted.")
                if (item.leadsTo?.let { target(it) } == null) throw IOException("“${to.name}” is a link to something that is not extracted with it, so it was left out.")
                if (!fs.makeLink(to, item.link!!)) throw IOException("Links can’t be stored there.")
                files++
            } catch (e: IOException) {
                failures += Failure(to, e.message ?: "Could not be extracted.")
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
            if (e.isDir && e.isLink) {
                failures += Failure(e.location, "This is a link to a folder, which was left out.")
                return
            }
            all += e to name
            if (e.isDir) try {
                vfs[e.location].listAll(e.location).forEach { gather(it, "$name/${it.location.name}") }
            } catch (x: IOException) {
                failures += Failure(e.location, x.message ?: "Could not be read.")
            }
        }
        for (s in sources) gather(vfs.stat(s) ?: throw NotFoundException(s), s.name)
        progress = progress.copy(totalFiles = all.size, totalBytes = all.sumOf { it.first.size })
        try {
            val out = Ending(fs.output(part).buffered(1 shl 18))
            // What was really written, in order: whether it is a folder, and whether it is a program.
            val rights = ArrayList<Pair<Boolean, Boolean>>()
            ZipOutputStream(out).use { zip ->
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
                    rights += e.isDir to (!e.isDir && vfs[e.location].isProgram(e.location))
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
                if (rights.any { it.second }) {
                    out.hold()
                    zip.finish()
                    out.release { withRights(it, rights) }
                }
            }
            fs.rename(part, target)
        } catch (e: Exception) {
            runCatching { fs.delete(part, false) }
            throw e
        }
        return Outcome(progress.files, 0, failures, emptyList(), listOf(target))
    }

    /** Can keep back the list of contents that ends a ZIP file. */
    private class Ending(out: java.io.OutputStream) : FilterOutputStream(out) {
        private var held: java.io.ByteArrayOutputStream? = null
        fun hold() { held = java.io.ByteArrayOutputStream() }
        fun release(change: (ByteArray) -> Unit) { val b = held!!.toByteArray(); held = null; change(b); out.write(b) }
        override fun write(b: Int) { (held ?: out).write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) = (held ?: out).write(b, off, len)
    }

    /** Java's ZIP files don't say what is a program. This fills it in, the way Unix writes it. */
    private fun withRights(list: ByteArray, rights: List<Pair<Boolean, Boolean>>) {
        val b = java.nio.ByteBuffer.wrap(list).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var at = 0
        for ((isDir, isProgram) in rights) {
            check(b.getInt(at) == 0x02014b50) { "unexpected ZIP contents" }
            b.put(at + 5, 3)
            b.putInt(at + 38, if (isDir) (0x41ED shl 16) or 0x10 else (if (isProgram) 0x81ED else 0x81A4) shl 16)
            at += 46 + listOf(28, 30, 32).sumOf { b.getShort(at + it).toInt() and 0xffff }
        }
    }

    private companion object {
        val packed = setOf("jpg", "jpeg", "png", "webp", "heic", "mp4", "mkv", "webm", "mov", "mp3", "m4a", "ogg", "opus", "flac", "zip", "7z", "rar", "gz", "xz", "bz2", "apk", "docx", "xlsx", "pptx", "epub")
    }
}
