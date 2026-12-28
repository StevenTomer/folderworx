package org.folderworx.archive

import android.system.OsConstants
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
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
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

class ArchiveLocked(val archive: Location, val wrong: Boolean) :
    IOException(if (wrong) "That password does not fit “${archive.name}”." else "“${archive.name}” is protected by a password.")

/** Looks into archives as if they were folders. Works for archives in any place, even inside other archives. */
class ArchiveFileSystem(private val vfs: Vfs, private val cache: File) : FileSystem {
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
            val name = index(archive).items[path]!!.raw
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

    /**
     * One pass over an archive with libarchive. The way its callbacks are set up is adapted from
     * ReadArchive in Material Files, Copyright (c) 2023 Hai Zhang, GPL-3.0.
     */
    private inner class Reader(private val archive: Location) : Closeable {
        private val handle = vfs[archive].open(archive)
        private var position = 0L
        private var order = 0
        private val raw = ArchiveNames.isSingleFile(archive.name)
        private var closed = false
        /** The current file is encrypted in a way libarchive can't undo. It can only do that for ZIP. */
        private var sealed = false
        private val a: Long

        init {
            var made = 0L
            try {
                made = Archive.readNew()
                a = made
                Archive.setCharset(a, "UTF-8".toByteArray())
                Archive.readSupportFilterAll(a)
                if (raw) Archive.readSupportFormatRaw(a) else Archive.readSupportFormatAll(a)
                Archive.readSetCallbackData(a, null)
                val bytes = ByteArray(1 shl 17)
                val buffer = ByteBuffer.allocateDirect(bytes.size)
                Archive.readSetReadCallback<Any?>(a) { _, _ ->
                    if (Thread.currentThread().isInterrupted) throw ArchiveException(OsConstants.EINTR, "interrupted")
                    val n = guard { handle.read(position, bytes, 0, bytes.size) }
                    if (n <= 0) null else {
                        position += n
                        buffer.clear()
                        buffer.put(bytes, 0, n)
                        buffer.flip()
                        buffer
                    }
                }
                Archive.readSetSkipCallback<Any?>(a) { _, _, n ->
                    val to = minOf(position + n, guard { handle.size() })
                    (to - position).also { position = to }
                }
                Archive.readSetSeekCallback<Any?>(a) { _, _, offset, whence ->
                    position = when (whence) {
                        OsConstants.SEEK_SET -> offset
                        OsConstants.SEEK_CUR -> position + offset
                        else -> guard { handle.size() } + offset
                    }
                    position
                }
                passwords[archive.toString()]?.let { Archive.readAddPassphrase(a, it.toByteArray()) }
                Archive.readOpen1(a)
            } catch (e: Exception) {
                if (made != 0L) runCatching { Archive.readFree(made) }
                runCatching { handle.close() }
                throw translate(e)
            }
        }

        private inline fun <T> guard(block: () -> T): T = try {
            block()
        } catch (e: IOException) {
            throw ArchiveException(Archive.ERRNO_FATAL, e.message ?: "The archive could not be read.", e)
        }

        private fun translate(e: Exception): Exception {
            if (e !is ArchiveException) return e
            val text = e.message.orEmpty()
            return when {
                e.code == OsConstants.EINTR -> InterruptedException()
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
                val e = Archive.readNextHeader(a)
                if (e == 0L) return null
                val at = order++
                val time = if (ArchiveEntry.mtimeIsSet(e)) ArchiveEntry.mtime(e) * 1000 else 0
                // A lone compressed file does not say how big it is inside.
                if (raw) return RawItem(at, ArchiveNames.withoutExtension(archive.name).toByteArray(), null, false, false, -1, time, false)
                val type = ArchiveEntry.filetype(e)
                val encrypted = ArchiveEntry.isDataEncrypted(e)
                sealed = encrypted && Archive.format(a) and Archive.FORMAT_BASE_MASK != Archive.FORMAT_ZIP
                return RawItem(
                    at, ArchiveEntry.pathname(e) ?: ByteArray(0), ArchiveEntry.pathnameUtf8(e), type == ArchiveEntry.AE_IFDIR,
                    type != ArchiveEntry.AE_IFDIR && type != ArchiveEntry.AE_IFREG && type != 0,
                    if (ArchiveEntry.sizeIsSet(e)) ArchiveEntry.size(e) else -1, time, encrypted, sealed,
                )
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
                val buffer = ByteBuffer.wrap(b, off, len)
                try {
                    Archive.readData(a, buffer)
                } catch (e: Exception) {
                    throw translate(e)
                }
                val n = buffer.position() - off
                return if (n > 0) n else -1
            }
            override fun close() { if (closeAll) this@Reader.close() }
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { Archive.readFree(a) }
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
)

data class ArchiveItem(
    val path: String, val isDir: Boolean, val size: Long, val modified: Long, val isLink: Boolean,
    /** Can be read with the right password. */
    val encrypted: Boolean,
    /** Its number in the archive, or -1 for folders the archive only implies. */
    val raw: Int,
)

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
                items[path] = ArchiveItem(path, isDir, if (isDir) 0 else r.size, r.modified, r.isLink, r.encrypted && !r.sealed, r.order)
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
