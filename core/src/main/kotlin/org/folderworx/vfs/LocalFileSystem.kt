package org.folderworx.vfs

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** Files on the device, SD cards and readable USB drives. */
open class LocalFileSystem(private val denied: (name: String) -> String = { "Android does not allow access to “$it”." }) : FileSystem {
    protected open fun path(l: Location): Path = l.file.toPath()

    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) = translate(dir) {
        if (isBlocked(dir.path)) throw AccessException(BLOCKED)
        Files.newDirectoryStream(path(dir)).use { stream ->
            var batch = ArrayList<Entry>(BATCH)
            for (p in stream) {
                val name = p.fileName.toString()
                if (!Location.isSafeName(name)) continue
                entry(dir.child(name), p)?.let(batch::add)
                if (batch.size == BATCH) {
                    onBatch(batch)
                    batch = ArrayList(BATCH)
                }
            }
            if (batch.isNotEmpty()) onBatch(batch)
        }
    }

    override fun stat(location: Location) = entry(location, path(location))

    protected open fun entry(location: Location, p: Path): Entry? {
        val own = runCatching { Files.readAttributes(p, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull() ?: return null
        val link = own.isSymbolicLink
        // A broken link is still listed, as a file, so it can be deleted.
        val a = if (link) runCatching { Files.readAttributes(p, BasicFileAttributes::class.java) }.getOrDefault(own) else own
        return Entry(location, a.isDirectory, if (a.isDirectory) 0 else a.size(), a.lastModifiedTime().toMillis(), link)
    }

    override fun open(location: Location, write: Boolean): FileHandle = translate(location) {
        if (!Files.exists(path(location))) throw NotFoundException(location)
        // Reading a pipe or a device could wait forever.
        if (isDevice(path(location))) throw IOException("“${location.name}” is not an ordinary file.")
        val f = RandomAccessFile(path(location).toFile(), if (write) "rw" else "r")
        object : FileHandle {
            override fun size() = f.length()
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                f.seek(position)
                return f.read(buffer, offset, length)
            }
            override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
                f.seek(position)
                f.write(buffer, offset, length)
            }
            override fun truncate(size: Long) = f.setLength(size)
            override fun sync() = f.fd.sync()
            override fun close() = f.close()
        }
    }

    override fun output(location: Location): OutputStream = translate(location) { FileOutputStream(path(location).toFile()) }

    override fun mkdir(location: Location): Unit = translate(location) {
        if (Files.exists(path(location), NOFOLLOW_LINKS)) throw ExistsException(location)
        Files.createDirectory(path(location))
    }

    override fun rename(from: Location, to: Location): Unit = translate(from) {
        val source = path(from)
        val target = path(to)
        // Shared storage ignores case, so "a.txt" to "A.txt" looks like a clash with itself.
        if (Files.exists(target, NOFOLLOW_LINKS) && !(from.path.equals(to.path, ignoreCase = true) && Files.isSameFile(source, target))) {
            throw ExistsException(to)
        }
        if (!move(source, target)) {
            if (!Files.exists(source, NOFOLLOW_LINKS)) throw NotFoundException(from)
            throw IOException("Could not rename “${from.name}”.")
        }
    }

    /** File.renameTo is a plain rename(2): it never falls back to a silent copy. */
    protected open fun move(source: Path, target: Path) = source.toFile().renameTo(target.toFile())

    override fun delete(location: Location, isDir: Boolean): Unit = translate(location) { Files.delete(path(location)) }

    override fun setModified(location: Location, time: Long) {
        path(location).toFile().setLastModified(time)
    }

    override fun freeSpace(location: Location): Long? {
        var f: File? = location.file
        while (f != null && !f.exists()) f = f.parentFile
        return f?.usableSpace
    }

    protected open fun isDevice(p: Path) = Files.readAttributes(p, BasicFileAttributes::class.java).isOther

    private inline fun <T> translate(l: Location, block: () -> T): T = try {
        block()
    } catch (_: NoSuchFileException) {
        throw NotFoundException(l)
    } catch (_: AccessDeniedException) {
        throw AccessException(if (isBlocked(l.path)) BLOCKED else denied(l.name))
    } catch (_: DirectoryNotEmptyException) {
        throw IOException("The folder “${l.name}” is not empty.")
    } catch (e: FileSystemException) {
        throw IOException(e.reason ?: "Could not use “${l.name}”.", e)
    }

    companion object {
        private const val BATCH = 400
        const val BLOCKED = "Android keeps this folder private. Without root, no file manager can show other apps' files here."
        private val blocked = Regex("""^/storage/(emulated/\d+|[^/]+)/Android/(data|obb)(/.*)?$""", RegexOption.IGNORE_CASE)
        fun isBlocked(path: String) = blocked.matches(path)
    }
}
