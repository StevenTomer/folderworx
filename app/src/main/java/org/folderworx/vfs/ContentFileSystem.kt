package org.folderworx.vfs

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Single files handed over by other apps, so they can be copied like any other file. Read-only. */
class ContentFileSystem(private val context: Context) : FileSystem {
    override val writable get() = false
    private fun uri(l: Location) = Uri.parse(l.authority)

    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) = throw IOException("This is not a folder.")
    override fun stat(location: Location) = Entry(location, false, sizeOf(uri(location)))

    private fun sizeOf(uri: Uri): Long = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
        }
    }.getOrNull() ?: -1

    override fun input(location: Location): InputStream = try {
        context.contentResolver.openInputStream(uri(location))
    } catch (e: SecurityException) {
        throw IOException("The other app did not allow reading “${location.name}”.", e)
    } ?: throw NotFoundException(location)

    override fun open(location: Location, write: Boolean): FileHandle {
        if (write) readOnly()
        val fd = context.contentResolver.openFileDescriptor(uri(location), "r") ?: throw NotFoundException(location)
        val channel = FileInputStream(fd.fileDescriptor).channel
        return object : FileHandle {
            override fun size() = channel.size()
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int) =
                channel.read(java.nio.ByteBuffer.wrap(buffer, offset, length), position)
            override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = readOnly()
            override fun truncate(size: Long) = readOnly()
            override fun close() { channel.close(); fd.close() }
        }
    }

    override fun output(location: Location): OutputStream = readOnly()
    override fun mkdir(location: Location) = readOnly()
    override fun rename(from: Location, to: Location) = readOnly()
    override fun delete(location: Location, isDir: Boolean) = readOnly()
    override fun setModified(location: Location, time: Long) = readOnly()
    private fun readOnly(): Nothing = throw IOException("This file can only be read.")

    companion object {
        const val SCHEME = "content"
        fun location(context: Context, uri: Uri): Location {
            val name = runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.getOrNull() ?: uri.lastPathSegment
            val safe = name.orEmpty().substringAfterLast('/').replace('\u0000', '_').takeIf(Location::isSafeName) ?: "file"
            return Location(SCHEME, uri.toString(), "/$safe")
        }
    }
}
