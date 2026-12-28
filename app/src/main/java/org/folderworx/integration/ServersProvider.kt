package org.folderworx.integration

import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import org.folderworx.FolderWorX
import org.folderworx.R
import org.folderworx.net.ConnectionQuestion
import org.folderworx.ops.Transfer
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotFoundException
import org.folderworx.vfs.listAll
import java.io.FileNotFoundException
import java.io.IOException

/** Puts the saved servers into Android's own Open and Save dialogs, so every app can use them. */
class ServersProvider : DocumentsProvider() {
    private val graph get() = (context!!.applicationContext as FolderWorX).graph
    private val vfs get() = graph.vfs

    override fun onCreate() = true

    private fun location(id: String): Location = Location.parse(id)?.takeIf { it.isNetwork } ?: throw FileNotFoundException("Unknown document")

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: ROOT)
        for (s in graph.servers.servers.value) c.newRow().apply {
            add(Root.COLUMN_ROOT_ID, s.id)
            add(Root.COLUMN_DOCUMENT_ID, s.at(s.start).toString())
            add(Root.COLUMN_TITLE, s.name)
            add(Root.COLUMN_SUMMARY, listOfNotNull(if (s.scheme == Location.SMB) "Windows share" else "SFTP", s.user.ifEmpty { null }, "FolderWorX").joinToString(", "))
            add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
            add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
        }
        return c
    }

    private fun MatrixCursor.add(e: Entry) {
        val l = e.location
        // Files can't be put next to the shares themselves.
        val inShare = l.scheme != Location.SMB || !l.isRoot
        val fixed = l.isRoot || l.scheme == Location.SMB && l.parent!!.isRoot
        var flags = if (e.isDir) (if (inShare) Document.FLAG_DIR_SUPPORTS_CREATE else 0) else Document.FLAG_SUPPORTS_WRITE
        if (!fixed) flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, l.toString())
            add(Document.COLUMN_DISPLAY_NAME, if (l.isRoot) graph.servers.find(l.authority)?.name ?: "/" else l.name)
            add(Document.COLUMN_MIME_TYPE, if (e.isDir) Document.MIME_TYPE_DIR else Mime.of(l.name))
            add(Document.COLUMN_SIZE, if (e.isDir) null else e.size)
            add(Document.COLUMN_LAST_MODIFIED, e.modified.takeIf { it > 0 })
            add(Document.COLUMN_FLAGS, flags)
        }
    }

    private fun <T> guard(block: () -> T): T = try {
        block()
    } catch (e: FileNotFoundException) {
        throw e
    } catch (e: IOException) {
        throw FileNotFoundException(e.message)
    }

    override fun queryDocument(id: String, projection: Array<out String>?): Cursor {
        val l = location(id)
        val c = MatrixCursor(projection ?: DOCUMENT)
        // The top folder is described without connecting, so the list of places never hangs on a server that is off.
        val top = graph.servers.find(l.authority)?.let { it.at(it.start) == l } == true
        c.add(if (top) Entry(l, true) else guard { vfs.stat(l) ?: throw NotFoundException(l) })
        return c
    }

    override fun queryChildDocuments(parent: String, projection: Array<out String>?, order: String?): Cursor {
        var problem: String? = null
        val c = object : MatrixCursor(projection ?: DOCUMENT) {
            override fun getExtras() = Bundle().apply { problem?.let { putString(DocumentsContract.EXTRA_ERROR, it) } }
        }
        val l = location(parent)
        try {
            vfs[l].listAll(l).filter { !it.isHidden }.forEach { c.add(it) }
        } catch (e: ConnectionQuestion) {
            problem = "${e.message} Open it in FolderWorX first."
        } catch (e: IOException) {
            problem = e.message
        }
        c.setNotificationUri(context!!.contentResolver, DocumentsContract.buildChildDocumentsUri(authority(), parent))
        return c
    }

    private fun authority() = "${context!!.packageName}.documents"

    override fun openDocument(id: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        FileProvider.open(context!!, vfs, location(id), mode)

    override fun isChildDocument(parent: String, id: String) = location(parent).contains(location(id))

    override fun createDocument(parent: String, type: String, name: String): String = guard {
        val dir = location(parent)
        val isDir = type == Document.MIME_TYPE_DIR
        val clean = name.replace('/', '_').takeIf(Location::isSafeName) ?: "file"
        val fs = vfs[dir]
        var l = dir.child(clean)
        var n = 2
        while (fs.stat(l) != null) l = dir.child(Transfer.numbered(clean, n++, isDir))
        if (isDir) fs.mkdir(l) else fs.output(l).close()
        changed(l)
        l.toString()
    }

    override fun renameDocument(id: String, name: String): String = guard {
        val from = location(id)
        val to = from.parent!!.child(name.replace('/', '_'))
        vfs[from].rename(from, to)
        changed(from, to)
        to.toString()
    }

    override fun deleteDocument(id: String) = guard {
        val l = location(id)
        Transfer(vfs, object : org.folderworx.ops.Control {}).delete(listOf(l)).failures.firstOrNull()?.let { throw IOException(it.reason) }
        changed(l)
    }

    private fun changed(vararg l: Location) {
        l.mapNotNull { it.parent }.distinct().forEach {
            context!!.contentResolver.notifyChange(DocumentsContract.buildChildDocumentsUri(authority(), it.toString()), null)
        }
        graph.jobs.notifyChanged(l.toSet())
    }

    private companion object {
        val ROOT = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_ICON, Root.COLUMN_FLAGS)
        val DOCUMENT = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )
    }
}
