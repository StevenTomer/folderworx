package org.folderworx.archive

import org.folderworx.ops.Control
import org.folderworx.vfs.AccessException
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileHandle
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotFoundException
import org.folderworx.vfs.Vfs
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

class ArchiveLocked(val archive: Location, val wrong: Boolean) :
    IOException(if (wrong) "That password does not fit “${archive.name}”." else "“${archive.name}” is protected by a password.")

/** Looks into archives as if they were folders. Works for archives in any place, even inside other archives. */
class ArchiveFileSystem(private val vfs: Vfs, private val cache: File, private val library: ArchiveLibrary) : FileSystem {
    override val writable get() = false
    private val passwords = ConcurrentHashMap<String, String>()
    private val indexes = object : LinkedHashMap<String, Pair<String, ArchiveIndex>>(8, .75f, true) {
        override fun removeEldestEntry(e: Map.Entry<String, Pair<String, ArchiveIndex>>) = size > 8
    }

    init {
        // Whatever the last session unpacked for other apps is no longer needed.
        cache.deleteRecursively()
    }

    fun setPassword(archive: Location, password: String) { passwords[archive.toString()] = password }
    fun forgetPassword(archive: Location) { passwords.remove(archive.toString()) }

    private fun stamp(archive: Location): String {
        val e = vfs.stat(archive) ?: throw NotFoundException(archive)
        return "${e.size}/${e.modified}"
    }

    fun index(archive: Location): ArchiveIndex {
        val now = stamp(archive)
        val key = archive.toString()
        synchronized(indexes) { indexes[key] }?.let { (at, index) -> if (at == now) return index }
        val fresh = Reader(archive).use { r ->
            val items = ArrayList<RawItem>()
            while (true) items += r.next() ?: break
            ArchiveIndex.build(items)
        }
        synchronized(indexes) { indexes[key] = now to fresh }
        return fresh
    }

    /** True when something inside is encrypted and no password that works is known yet. */
    fun needsPassword(archive: Location): Boolean {
        val probe = index(archive).items.values.filter { it.encrypted && !it.isDir }.minByOrNull { it.size } ?: return false
        if (passwords[archive.toString()] == null) return true
        // Reading the smallest one to its end also checks its checksum.
        return try {
            stream(archive, probe.path).use { s -> val b = ByteArray(65536); while (s.read(b) >= 0) Unit }
            false
        } catch (_: ArchiveLocked) {
            true
        }
    }

    private fun item(l: Location) = index(container(l)).items[l.path] ?: throw NotFoundException(l)
    private fun entry(l: Location, i: ArchiveItem) = Entry(l, i.isDir, i.size, i.modified, i.isLink)

    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) {
        val index = index(container(dir))
        onBatch((index.children[dir.path] ?: throw NotFoundException(dir)).map { entry(dir.copy(path = it.path), it) })
    }

    override fun stat(location: Location): Entry? = index(container(location)).items[location.path]?.let { entry(location, it) }

    override fun input(location: Location): InputStream {
        val i = item(location)
        if (i.isDir) throw IOException("“${location.name}” is a folder.")
        return stream(container(location), i.path)
    }

    private fun stream(archive: Location, path: String): InputStream {
        val r = Reader(archive)
        try {
            val items = index(archive).items
            var i = items[path]!!
            var steps = 0
            // What a link leads to, for as long as that is in here too.
            while (i.isLink && steps++ < 20) i = i.leadsTo?.let { items[it] }?.takeIf { !it.isDir } ?: throw IOException("“${i.path.substringAfterLast('/')}” is a link to something outside of this archive, or to a folder.")
            val name = (i.sameAs?.let { items[it] } ?: i).raw
            while (true) {
                val next = r.next() ?: throw NotFoundException(Location(Location.ARCHIVE, archive.toString(), path))
                if (next.order == name) return r.data()
            }
        } catch (e: Exception) {
            r.close()
            throw e
        }
    }

    /** Other apps jump around in files, which archives can't do, so the file is unpacked first. */
    override fun open(location: Location, write: Boolean): FileHandle {
        if (write) readOnly()
        val key = "$location ${stamp(container(location))}"
        val file = File(cache, MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) })
        synchronized(this) {
            if (!file.exists()) {
                cache.mkdirs()
                if (item(location).size > cache.usableSpace - 50_000_000) throw IOException("There is not enough free space to unpack “${location.name}”.")
                val part = File(file.path + ".part")
                try {
                    input(location).use { i -> part.outputStream().use { i.copyTo(it, 1 shl 18) } }
                    if (!part.renameTo(file)) throw IOException("“${location.name}” could not be unpacked.")
                } finally {
                    part.delete()
                }
            }
        }
        val f = RandomAccessFile(file, "r")
        return object : FileHandle {
            override fun size() = f.length()
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int { f.seek(position); return f.read(buffer, offset, length) }
            override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = readOnly()
            override fun truncate(size: Long) = readOnly()
            override fun close() = f.close()
        }
    }

    override fun output(location: Location): OutputStream = readOnly()
    override fun mkdir(location: Location) = readOnly()
    override fun rename(from: Location, to: Location) = readOnly()
    override fun delete(location: Location, isDir: Boolean) = readOnly()
    override fun setModified(location: Location, time: Long) = readOnly()
    private fun readOnly(): Nothing = throw AccessException("Archives can’t be changed from inside. Extract the files first.")

    /** Goes through the whole archive once. [visit] gets a stream for each file it should unpack. */
    fun each(archive: Location, control: Control, visit: (ArchiveItem, InputStream) -> Unit) {
        val index = index(archive)
        val byOrder = index.items.values.associateBy { it.raw }
        Reader(archive).use { r ->
            while (true) {
                control.checkpoint()
                val raw = r.next() ?: break
                byOrder[raw.order]?.let { visit(it, r.data(closeAll = false)) }
            }
        }
    }

    /** One pass over an archive. */
    private inner class Reader(private val archive: Location) : Closeable {
        private val handle = vfs[archive].open(archive)
        private val raw = ArchiveNames.isSingleFile(archive.name)
        private var order = 0
        private var closed = false
        /** The current file is encrypted in a way the library can't undo. */
        private var sealed = false
        private val pass = try {
            library.read(handle, raw, passwords[archive.toString()])
        } catch (e: Exception) {
            runCatching { handle.close() }
            throw translate(e)
        }

        private fun translate(e: Exception): Exception {
            if (e !is ArchiveError) return e
            val text = e.message.orEmpty()
            return when {
                "ncorrect passphrase" in text -> ArchiveLocked(archive, true)
                "assphrase required" in text -> ArchiveLocked(archive, passwords[archive.toString()] != null)
                "ncrypt" in text -> IOException("This kind of encryption is not supported.", e)
                "nrecognized archive format" in text -> IOException("“${archive.name}” is not an archive this app can read.", e)
                e.cause is IOException -> e.cause as IOException
                else -> IOException("“${archive.name}” is damaged or can’t be read: $text", e)
            }
        }

        fun next(): RawItem? {
            try {
                val h = pass.next() ?: return null
                val at = order++
                // A lone compressed file does not say how big it is inside.
                if (raw) return RawItem(at, ArchiveNames.withoutExtension(archive.name).toByteArray(), null, false, false, -1, h.modified, false)
                sealed = h.sealed
                return RawItem(at, h.name, h.utf8, h.isDir, h.isSpecial, h.size, h.modified, h.encrypted, h.sealed, h.link, h.sameAs, h.isProgram)
            } catch (e: Exception) {
                throw translate(e)
            }
        }

        fun data(closeAll: Boolean = true): InputStream = object : InputStream() {
            private val one = ByteArray(1)
            override fun read() = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (sealed) throw IOException("This kind of encryption is not supported.")
                return try { pass.read(b, off, len) } catch (e: Exception) { throw translate(e) }
            }
            override fun close() { if (closeAll) this@Reader.close() }
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { pass.close() }
            handle.close()
        }
    }

    companion object {
        fun root(archive: Location) = Location(Location.ARCHIVE, archive.toString(), "/")
        fun container(l: Location): Location = Location.parse(l.authority) ?: throw NotFoundException(l)
    }
}

/** A header as read, before its name has been worked out. */
class RawItem(
    val order: Int, val nameBytes: ByteArray, val name: String?, val isDir: Boolean, val isLink: Boolean,
    val size: Long, val modified: Long, val encrypted: Boolean, val sealed: Boolean = false,
    val link: String? = null, val sameAs: String? = null, val isProgram: Boolean = false,
)

data class ArchiveItem(
    val path: String, val isDir: Boolean, val size: Long, val modified: Long, val isLink: Boolean,
    /** Can be read with the right password. */
    val encrypted: Boolean,
    /** Its number in the archive, or -1 for folders the archive only implies. */
    val raw: Int,
    /** Where a link leads, as written in the archive. */
    val link: String? = null,
    /** The path of the file in this archive that holds the content, if it isn't this one. */
    val sameAs: String? = null,
    val isProgram: Boolean = false,
) {
    /** Where a link leads inside the archive. Null if it leads out of it. */
    val leadsTo: String? get() {
        if (link == null || link.startsWith("/") || '\u0000' in link) return null
        val at = ArrayList(path.split('/').filter { it.isNotEmpty() }.dropLast(1))
        for (s in link.split('/')) when (s) { "", "." -> Unit; ".." -> at.removeLastOrNull() ?: return null; else -> at += s }
        return "/" + at.joinToString("/")
    }
}

/** The tree inside an archive. */
class ArchiveIndex(val items: Map<String, ArchiveItem>, val children: Map<String, List<ArchiveItem>>, val unsafe: Int) {
    companion object {
        fun build(raw: List<RawItem>): ArchiveIndex {
            val charset by lazy { ArchiveNames.charset(raw.filter { it.name == null }.map { it.nameBytes }) }
            val items = LinkedHashMap<String, ArchiveItem>()
            items["/"] = ArchiveItem("/", true, 0, 0, false, false, -1)
            var unsafe = 0
            for (r in raw) {
                val name = r.name ?: String(r.nameBytes, charset)
                // An archive must never reach outside of itself.
                if (name.split('/').any { it == ".." } || '\u0000' in name) { unsafe++; continue }
                val path = Location.normalize(name)
                if (path == "/") continue
                val isDir = r.isDir || name.endsWith("/")
                // "a" can't be both a file and the folder that holds "a/b".
                if (!isDir && items[path]?.isDir == true) { unsafe++; continue }
                items[path] = ArchiveItem(path, isDir, if (isDir) 0 else r.size, r.modified, r.isLink, r.encrypted && !r.sealed, r.order, r.link, isProgram = r.isProgram)
                // Only the first of several names for one file comes with its content.
                if (!isDir && !r.isLink && r.sameAs != null && r.size <= 0) {
                    val first = items[Location.normalize(r.sameAs)]
                    if (first == null || first.isDir || first.path == path) { items.remove(path); unsafe++; continue }
                    items[path] = first.copy(path = path, raw = r.order, sameAs = first.sameAs ?: first.path)
                }
            }
            for (path in items.keys.toList()) {
                var up = path.substringBeforeLast('/')
                while (up.isNotEmpty()) {
                    val there = items[up]
                    if (there?.isDir == true) break
                    items[up] = ArchiveItem(up, true, 0, there?.modified ?: 0, false, false, -1)
                    up = up.substringBeforeLast('/')
                }
            }
            val children = items.values.filter { it.path != "/" }.groupBy { it.path.substringBeforeLast('/').ifEmpty { "/" } }.toMutableMap()
            items.values.filter { it.isDir }.forEach { children.getOrPut(it.path) { emptyList() } }
            return ArchiveIndex(items, children, unsafe)
        }
    }
}

object ArchiveNames {
    private val packers = setOf("gz", "bz2", "xz", "zst", "lzma")

    /** "notes.txt.gz" holds one file. "x.tar.gz" and "x.tgz" hold many. */
    fun isSingleFile(name: String): Boolean {
        val lower = name.lowercase()
        return lower.substringAfterLast('.') in packers && !lower.substringBeforeLast('.').endsWith(".tar")
    }

    fun withoutExtension(name: String): String {
        val base = name.substringBeforeLast('.', name).let { if (it.lowercase().endsWith(".tar")) it.dropLast(4) else it }
        return base.ifEmpty { name }
    }

    /** Old archives don't say how their names are written. */
    fun charset(names: List<ByteArray>): Charset {
        val all = names.fold(java.io.ByteArrayOutputStream()) { o, b -> o.apply { write(b); write('\n'.code) } }.toByteArray()
        if (org.folderworx.text.Encodings.isUtf8(all)) return Charsets.UTF_8
        org.folderworx.text.Encodings.guess(all)?.let { return it }
        return runCatching { Charset.forName("IBM437") }.getOrDefault(Charsets.ISO_8859_1)
    }
}
