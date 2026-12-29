package org.folderworx.vfs

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * USB drives that Android won't show as an ordinary path, reached through the grant from its own
 * folder picker. The authority is the granted tree. Only Android's own storage provider is
 * supported, because there a document's id is simply "volume:path".
 */
class SafFileSystem(private val context: Context) : FileSystem {
    private val resolver get() = context.contentResolver
    private val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

    private fun id(l: Location): String {
        val top = DocumentsContract.getTreeDocumentId(Uri.parse(l.authority)).trimEnd('/')
        return if (l.isRoot) top else if (top.endsWith(":")) top + l.path.drop(1) else top + l.path
    }

    private fun uri(l: Location) = DocumentsContract.buildDocumentUriUsingTree(Uri.parse(l.authority), id(l))

    private fun <T> guard(l: Location, block: () -> T): T = try {
        block()
    } catch (_: SecurityException) {
        throw AccessException("Android no longer allows access to this drive. Choose it again from the list of places.")
    } catch (_: java.io.FileNotFoundException) {
        throw NotFoundException(l)
    } catch (e: IllegalArgumentException) {
        throw if (e.cause is java.io.FileNotFoundException || "not found" in e.message.orEmpty() || "Missing file" in e.message.orEmpty()) NotFoundException(l) else IOException(e.message, e)
    } catch (e: IllegalStateException) {
        throw IOException(e.message, e)
    } catch (e: UnsupportedOperationException) {
        throw IOException("This drive does not allow that.", e)
    }

    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) = guard(dir) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(Uri.parse(dir.authority), id(dir))
        val c = resolver.query(children, columns, null, null, null) ?: throw NotFoundException(dir)
        c.use {
            val out = ArrayList<Entry>()
            while (it.moveToNext()) {
                val name = it.getString(0)
                if (Location.isSafeName(name)) out += entry(dir.child(name), it)
            }
            onBatch(out)
        }
    }

    private fun entry(l: Location, c: android.database.Cursor): Entry {
        val isDir = c.getString(1) == Document.MIME_TYPE_DIR
        return Entry(l, isDir, if (isDir) 0 else c.getLong(2), c.getLong(3))
    }

    override fun stat(location: Location): Entry? = try {
        guard(location) { resolver.query(uri(location), columns, null, null, null)?.use { if (it.moveToFirst()) entry(location, it) else null } }
    } catch (_: NotFoundException) {
        null
    }

    private fun descriptor(l: Location, mode: String): ParcelFileDescriptor = guard(l) { resolver.openFileDescriptor(uri(l), mode) } ?: throw NotFoundException(l)

    override fun open(location: Location, write: Boolean): FileHandle {
        val fd = descriptor(location, if (write) "rw" else "r")
        val read = FileInputStream(fd.fileDescriptor).channel
        val out = if (write) FileOutputStream(fd.fileDescriptor).channel else null
        return object : FileHandle {
            override fun size() = read.size()
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int) = read.read(ByteBuffer.wrap(buffer, offset, length), position)
            override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
                val b = ByteBuffer.wrap(buffer, offset, length)
                var at = position
                while (b.hasRemaining()) at += out!!.write(b, at)
            }
            override fun truncate(size: Long) { out!!.truncate(size) }
            override fun close() = fd.close()
        }
    }

    override fun input(location: Location): InputStream = ParcelFileDescriptor.AutoCloseInputStream(descriptor(location, "r"))

    override fun output(location: Location): OutputStream {
        if (stat(location) == null) create(location, "application/octet-stream")
        return ParcelFileDescriptor.AutoCloseOutputStream(descriptor(location, "wt"))
    }

    private fun create(l: Location, type: String) {
        val made = guard(l) { DocumentsContract.createDocument(resolver, uri(l.parent!!), type, l.name) } ?: throw IOException("“${l.name}” could not be created.")
        // The provider may choose another name. That would break everything that comes after.
        if (DocumentsContract.getDocumentId(made) != id(l)) {
            runCatching { DocumentsContract.deleteDocument(resolver, made) }
            throw IOException("This drive can’t store a file called “${l.name}”.")
        }
    }

    override fun mkdir(location: Location) {
        if (stat(location) != null) throw ExistsException(location)
        create(location, Document.MIME_TYPE_DIR)
    }

    override fun rename(from: Location, to: Location) {
        if (from.authority != to.authority) throw IOException("These are on different drives.")
        if (stat(to) != null) throw ExistsException(to)
        guard(from) {
            if (from.parent == to.parent) DocumentsContract.renameDocument(resolver, uri(from), to.name)
            else if (from.name == to.name) DocumentsContract.moveDocument(resolver, uri(from), uri(from.parent!!), uri(to.parent!!))
            else throw IOException("This drive can’t move and rename in one step.")
        } ?: throw IOException("“${from.name}” could not be renamed.")
        if (stat(to) == null) throw IOException("“${from.name}” could not be renamed.")
    }

    override fun delete(location: Location, isDir: Boolean) {
        // The provider would delete a full folder without a word.
        if (isDir && listAll(location).isNotEmpty()) throw IOException("The folder “${location.name}” is not empty.")
        if (!guard(location) { DocumentsContract.deleteDocument(resolver, uri(location)) }) throw IOException("“${location.name}” could not be deleted.")
    }

    /** Android offers no way to do this here, and a wrong date is better than a failed copy. */
    override fun setModified(location: Location, time: Long) = Unit
    override fun keepsTimes(location: Location) = false

    override fun freeSpace(location: Location): Long? = null
}
