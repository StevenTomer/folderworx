package org.folderworx.vfs

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/** Changes were made, but could not be brought back to the server. They are still in [copy]. */
class NotSaved(val copy: File, cause: IOException) : IOException(cause.message, cause)

/**
 * Reads anywhere in a file from a server that can only send it from some point on. Reading straight
 * ahead, which is the usual thing, takes a single request.
 */
class StreamHandle(private val size: Long, private val from: (Long) -> InputStream) : FileHandle {
    private var stream: InputStream? = null
    private var at = 0L

    override fun size() = size

    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (position >= size) return -1
        if (length == 0) return 0
        try {
            if (stream == null || position < at || position - at > NEAR) {
                close()
                stream = from(position)
                at = position
            }
            val s = stream!!
            while (at < position) {
                val n = s.read(skipped, 0, minOf(position - at, skipped.size.toLong()).toInt())
                if (n < 0) return -1
                at += n
            }
            val n = s.read(buffer, offset, length)
            if (n > 0) at += n
            return n
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    private val skipped by lazy { ByteArray(16 * 1024) }

    override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = throw IOException("Opened for reading only.")
    override fun truncate(size: Long) = throw IOException("Opened for reading only.")

    override fun close() {
        val s = stream
        stream = null
        runCatching { s?.close() }
    }

    private companion object {
        /** Reading on is quicker than asking anew, up to about this distance. */
        const val NEAR = 512 * 1024L
    }
}

/** Changes a file on a server that only takes whole files: it is edited here, and sent when it is closed. */
class EditedCopy(private val size: Long, private val temp: File, private val fetch: (File) -> Unit, private val send: (File) -> Unit) : FileHandle {
    private var file: RandomAccessFile? = null
    private var dirty = false

    /** Only fetched when somebody needs what is in it. */
    private fun open(empty: Boolean = false): RandomAccessFile = file ?: run {
        try {
            if (empty) temp.writeBytes(ByteArray(0)) else fetch(temp)
            RandomAccessFile(temp, "rw").also { file = it }
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    override fun size() = file?.length() ?: size

    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        val f = open()
        if (position >= f.length()) return -1
        f.seek(position)
        return f.read(buffer, offset, length)
    }

    override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
        val f = open()
        f.seek(position)
        f.write(buffer, offset, length)
        dirty = true
    }

    override fun truncate(size: Long) {
        if (size == size()) return
        open(empty = size == 0L).setLength(size)
        dirty = true
    }

    override fun sync() {
        if (!dirty) return
        file!!.fd.sync()
        send(temp)
        dirty = false
    }

    override fun close() {
        if (file == null) return
        try {
            sync()
        } catch (e: IOException) {
            file!!.close()
            file = null
            throw NotSaved(temp, e)
        }
        file!!.close()
        file = null
        temp.delete()
    }
}
