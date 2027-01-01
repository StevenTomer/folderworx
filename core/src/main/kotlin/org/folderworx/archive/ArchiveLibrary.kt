package org.folderworx.archive

import org.folderworx.vfs.FileHandle
import java.io.Closeable

/** What the library says about one file in an archive. */
class ArchiveHeader(
    val name: ByteArray, val utf8: String?, val isDir: Boolean,
    /** A link or a device, not a file or folder. */
    val isSpecial: Boolean,
    /** -1 if not known. */
    val size: Long, val modified: Long, val encrypted: Boolean,
    /** Encrypted in a way the library can't undo. */
    val sealed: Boolean,
    /** Where a link leads. */
    val link: String? = null,
    /** Another file in the archive that holds the content of this one as well. */
    val sameAs: String? = null,
    val isProgram: Boolean = false,
)

/** Goes through an archive once, from the first file to the last. */
interface ArchivePass : Closeable {
    /** Null at the end. */
    fun next(): ArchiveHeader?
    /** Reads from the current file. -1 at its end. */
    fun read(b: ByteArray, off: Int, len: Int): Int
}

/** libarchive, which Android and PCs reach in different ways. */
interface ArchiveLibrary {
    /** With [raw], the archive is one compressed file without a list of names. Does not close [from]. */
    fun read(from: FileHandle, raw: Boolean, password: String?): ArchivePass
}

/** libarchive's own message. The cause is set if reading the archive file itself failed. */
class ArchiveError(message: String, cause: Throwable? = null) : Exception(message, cause)
