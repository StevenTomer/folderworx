package org.folderworx.vfs

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

data class Entry(
    val location: Location,
    val isDir: Boolean,
    val size: Long = 0,
    /** Milliseconds since 1970, or 0 when unknown. */
    val modified: Long = 0,
    val isLink: Boolean = false,
    /** Shown instead of the file name, for example for a server's share. */
    val label: String? = null,
    /** Marked as hidden, where that is not a matter of the name. */
    val markedHidden: Boolean = false,
) {
    val name get() = label ?: location.name
    val isHidden get() = markedHidden || location.name.startsWith(".")
    val extension get() = if (isDir) "" else location.name.substringAfterLast('.', "").lowercase()
}

/** Random access to an open file. One caller at a time. */
interface FileHandle : Closeable {
    fun size(): Long
    /** Reads up to [length] bytes; returns how many were read, or -1 at the end of the file. */
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int
    fun write(position: Long, buffer: ByteArray, offset: Int, length: Int)
    fun truncate(size: Long)
    fun sync() {}
}

/**
 * One kind of storage. Calls block, so run them on an IO dispatcher. Failures are thrown as
 * [IOException] with a message fit to show to a person.
 */
interface FileSystem {
    /** False for archives, which are read-only. */
    val writable: Boolean get() = true
    /** False for single files that can only be read. */
    fun canChange(location: Location): Boolean = writable

    /** Hands over the folder's contents in batches, so big folders appear at once. */
    fun list(dir: Location, onBatch: (List<Entry>) -> Unit)

    /** The entry, or null when nothing is there. */
    fun stat(location: Location): Entry?

    fun open(location: Location, write: Boolean = false): FileHandle
    fun input(location: Location): InputStream = HandleInput(open(location))
    /** Creates the file, or empties it if it exists. */
    fun output(location: Location): OutputStream
    /** The same when the [size] is known beforehand, which some servers need. Negative when it isn't. */
    fun output(location: Location, size: Long): OutputStream = output(location)

    fun mkdir(location: Location)
    /** Renames or moves within this file system. Fails rather than replace something. */
    fun rename(from: Location, to: Location)
    /** The name under which something called [name] can be stored here. */
    fun fitting(name: String): String = name
    /** Deletes one file, link or empty folder. Links are never followed. */
    fun delete(location: Location, isDir: Boolean)
    fun setModified(location: Location, time: Long)
    /** False where a copied file can't keep its date, or where listings only show it roughly. */
    fun keepsTimes(location: Location): Boolean = true

    /** Gives [to] the same access rights as [from], where there are any. */
    fun copyRights(from: Location, to: Location) {}

    /** Whether a copied link stays a link, as is usual on a PC. */
    val linksAsLinks: Boolean get() = false
    /** Makes the same link at [to]. */
    fun copyLink(from: Location, to: Location): Boolean = false

    /** Makes a link that leads to [target]. False where there are none. */
    fun makeLink(at: Location, target: String): Boolean = false

    /** Whether the file may be run as a program, where that is a matter of rights. */
    fun isProgram(location: Location): Boolean = false
    fun makeProgram(location: Location) {}

    /** False for other disks, and for what only looks like files, when looking through all of a disk. */
    fun belongs(dir: Location): Boolean = true

    /** Set when deleted things can be brought back on the server, to what it calls the place they go to. */
    val ownTrash: String? get() = null
    /** Puts a folder there with all that is in it. False if that isn't possible in one go. */
    fun discard(location: Location): Boolean = false

    /** Hands over what the server's own search finds below [dir], which may not be everything. */
    fun search(dir: Location, words: List<String>, each: (Entry) -> Unit) {}

    /** Free bytes at this place, or null when unknown. */
    fun freeSpace(location: Location): Long? = null

    /** Asks the server to copy without sending the data through this device. False if it can't. */
    fun copyWithin(from: Location, to: Location): Boolean = false
}

fun FileSystem.listAll(dir: Location): List<Entry> = buildList { list(dir) { addAll(it) } }

class NotFoundException(location: Location) : IOException("“${location.name}” is not there any more.")
class AccessException(message: String) : IOException(message)
class ExistsException(location: Location) : IOException("“${location.name}” already exists.")

private class HandleInput(private val handle: FileHandle) : InputStream() {
    private var position = 0L
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val n = handle.read(position, b, off, len)
        if (n > 0) position += n
        return n
    }

    override fun skip(n: Long): Long {
        val to = (position + n).coerceIn(position, maxOf(position, handle.size()))
        return (to - position).also { position = to }
    }

    override fun available() = (handle.size() - position).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    override fun close() = handle.close()
}
