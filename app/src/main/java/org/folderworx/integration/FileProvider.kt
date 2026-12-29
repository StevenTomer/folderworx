package org.folderworx.integration

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Base64
import android.widget.Toast
import org.folderworx.BuildConfig
import org.folderworx.FolderWorX
import org.folderworx.vfs.FileHandle
import org.folderworx.ops.Transfer
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotSaved
import org.folderworx.vfs.Vfs
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Lets another app open exactly the files it was given, wherever they are. Files on servers and
 * in archives are read piece by piece as the other app asks for them.
 */
class FileProvider : ContentProvider() {
    private val vfs get() = (context!!.applicationContext as FolderWorX).graph.vfs

    override fun onCreate() = true

    private fun location(uri: Uri): Location =
        uri.pathSegments.firstOrNull()?.let { runCatching { String(Base64.decode(it, FLAGS)) }.getOrNull() }?.let(Location::parse)
            ?: throw FileNotFoundException("Unknown file")

    override fun getType(uri: Uri) = Mime.of(location(uri).name)

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
        val l = location(uri)
        val columns = (projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            .filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
        val size = if (OpenableColumns.SIZE in columns) runCatching { vfs.stat(l)?.size }.getOrNull() else null
        return MatrixCursor(columns.toTypedArray(), 1).apply {
            addRow(columns.map { if (it == OpenableColumns.SIZE) size else l.name })
        }
    }

    override fun openFile(uri: Uri, mode: String) = open(context!!, vfs, location(uri), mode)

    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = throw UnsupportedOperationException()
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = throw UnsupportedOperationException()

    companion object {
        private const val AUTHORITY = "${BuildConfig.APPLICATION_ID}.files"
        private const val FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING

        fun uriFor(l: Location): Uri = Uri.Builder().scheme("content").authority(AUTHORITY)
            .appendPath(Base64.encodeToString(l.toString().toByteArray(), FLAGS)).appendPath(l.name).build()

        fun open(context: Context, vfs: Vfs, l: Location, mode: String): ParcelFileDescriptor {
            if (l.isLocal) return ParcelFileDescriptor.open(File(l.path), ParcelFileDescriptor.parseMode(mode))
            val write = 'w' in mode
            val thread = HandlerThread("file ${l.name}").apply { start() }
            try {
                if (write && !vfs[l].writable) throw FileNotFoundException("This file can only be read.")
                if (write && vfs.stat(l) == null) vfs[l].output(l).close()
                val handle = vfs[l].open(l, write)
                if (write && ('t' in mode || mode == "w")) handle.truncate(0)
                return context.getSystemService(StorageManager::class.java)
                    .openProxyFileDescriptor(ParcelFileDescriptor.parseMode(mode), Proxy(context.applicationContext, l.name, handle, thread), Handler(thread.looper))
            } catch (e: IOException) {
                thread.quitSafely()
                throw e as? FileNotFoundException ?: FileNotFoundException(e.message)
            }
        }
    }

    private class Proxy(private val context: Context, private val name: String, private val handle: FileHandle, private val thread: HandlerThread) : ProxyFileDescriptorCallback() {
        override fun onGetSize() = guard("size") { handle.size() }

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int = guard("read") {
            var n = 0
            while (n < size) {
                val got = handle.read(offset + n, data, n, size - n)
                if (got <= 0) break
                n += got
            }
            n
        }

        override fun onWrite(offset: Long, size: Int, data: ByteArray): Int = guard("write") {
            handle.write(offset, data, 0, size)
            size
        }

        override fun onFsync() = guard("fsync") { handle.sync() }

        override fun onRelease() {
            try {
                handle.close()
            } catch (e: NotSaved) {
                rescue(e)
            } catch (_: IOException) {
            }
            thread.quitSafely()
        }

        /** The other app believes that all is well, so what it wrote must not simply vanish. */
        private fun rescue(e: NotSaved) {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val kept = runCatching {
                val f = generateSequence(1) { it + 1 }.map { File(dir, if (it == 1) name else Transfer.numbered(name, it, false)) }.first { !it.exists() }
                e.copy.copyTo(f)
                e.copy.delete()
                f.name
            }.getOrNull()
            val text = "“$name” could not be saved on the server. " + if (kept != null) "Your version is in Download as “$kept”." else e.message.orEmpty()
            Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
        }

        private inline fun <T> guard(what: String, block: () -> T): T = try {
            block()
        } catch (e: IOException) {
            throw ErrnoException(what, OsConstants.EIO, e)
        }
    }
}
