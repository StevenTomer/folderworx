package org.folderworx.archive

import android.system.OsConstants
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
import org.folderworx.vfs.FileHandle
import java.io.IOException
import java.nio.ByteBuffer

object AndroidArchives : ArchiveLibrary {
    override fun read(from: FileHandle, raw: Boolean, password: String?): ArchivePass = Pass(from, raw, password)

    /**
     * The way the callbacks are set up is adapted from ReadArchive in Material Files,
     * Copyright (c) 2023 Hai Zhang, GPL-3.0.
     */
    private class Pass(private val handle: FileHandle, raw: Boolean, password: String?) : ArchivePass {
        private var position = 0L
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
                password?.let { Archive.readAddPassphrase(a, it.toByteArray()) }
                Archive.readOpen1(a)
            } catch (e: Exception) {
                if (made != 0L) runCatching { Archive.readFree(made) }
                throw translate(e)
            }
        }

        private inline fun <T> guard(block: () -> T): T = try {
            block()
        } catch (e: IOException) {
            throw ArchiveException(Archive.ERRNO_FATAL, e.message ?: "The archive could not be read.", e)
        }

        private fun translate(e: Exception): Exception = when {
            e !is ArchiveException -> e
            e.code == OsConstants.EINTR -> InterruptedException()
            else -> ArchiveError(e.message.orEmpty(), e.cause)
        }

        override fun next(): ArchiveHeader? = try {
            val e = Archive.readNextHeader(a)
            if (e == 0L) null else {
                val type = ArchiveEntry.filetype(e)
                val encrypted = ArchiveEntry.isDataEncrypted(e)
                ArchiveHeader(
                    ArchiveEntry.pathname(e) ?: ByteArray(0), ArchiveEntry.pathnameUtf8(e), type == ArchiveEntry.AE_IFDIR,
                    type != ArchiveEntry.AE_IFDIR && type != ArchiveEntry.AE_IFREG && type != 0,
                    if (ArchiveEntry.sizeIsSet(e)) ArchiveEntry.size(e) else -1,
                    if (ArchiveEntry.mtimeIsSet(e)) ArchiveEntry.mtime(e) * 1000 else 0, encrypted,
                    // libarchive can only decrypt ZIP.
                    encrypted && Archive.format(a) and Archive.FORMAT_BASE_MASK != Archive.FORMAT_ZIP,
                    ArchiveEntry.symlinkUtf8(e) ?: ArchiveEntry.symlink(e)?.decodeToString(),
                    ArchiveEntry.hardlinkUtf8(e) ?: ArchiveEntry.hardlink(e)?.decodeToString(),
                )
            }
        } catch (e: Exception) {
            throw translate(e)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val buffer = ByteBuffer.wrap(b, off, len)
            try { Archive.readData(a, buffer) } catch (e: Exception) { throw translate(e) }
            val n = buffer.position() - off
            return if (n > 0) n else -1
        }

        override fun close() = Archive.readFree(a)
    }
}
