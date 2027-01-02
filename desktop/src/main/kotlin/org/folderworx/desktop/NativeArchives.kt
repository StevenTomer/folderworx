package org.folderworx.desktop

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import org.folderworx.archive.ArchiveError
import org.folderworx.archive.ArchiveHeader
import org.folderworx.archive.ArchiveLibrary
import org.folderworx.archive.ArchivePass
import org.folderworx.vfs.FileHandle
import java.io.IOException

@Suppress("FunctionName", "ktlint")
private interface LibArchive : Library {
    fun interface Read : Callback { fun read(a: Pointer, data: Pointer?, buffer: PointerByReference): Long }
    fun interface Skip : Callback { fun skip(a: Pointer, data: Pointer?, n: Long): Long }
    fun interface Seek : Callback { fun seek(a: Pointer, data: Pointer?, offset: Long, whence: Int): Long }

    fun archive_read_new(): Pointer?
    fun archive_read_support_filter_all(a: Pointer): Int
    fun archive_read_support_format_all(a: Pointer): Int
    fun archive_read_support_format_raw(a: Pointer): Int
    fun archive_read_set_options(a: Pointer, o: String): Int
    fun archive_read_set_read_callback(a: Pointer, c: Read): Int
    fun archive_read_set_skip_callback(a: Pointer, c: Skip): Int
    fun archive_read_set_seek_callback(a: Pointer, c: Seek): Int
    fun archive_read_set_callback_data(a: Pointer, data: Pointer?): Int
    fun archive_read_add_passphrase(a: Pointer, p: ByteArray): Int
    fun archive_read_open1(a: Pointer): Int
    fun archive_read_next_header(a: Pointer, e: PointerByReference): Int
    fun archive_read_data(a: Pointer, b: Pointer, n: Long): Long
    fun archive_read_free(a: Pointer): Int
    fun archive_error_string(a: Pointer): String?
    fun archive_set_error(a: Pointer, number: Int, format: String, vararg text: Any)
    fun archive_format(a: Pointer): Int
    fun archive_entry_pathname(e: Pointer): Pointer?
    fun archive_entry_pathname_utf8(e: Pointer): Pointer?
    fun archive_entry_symlink(e: Pointer): Pointer?
    fun archive_entry_symlink_utf8(e: Pointer): Pointer?
    fun archive_entry_hardlink(e: Pointer): Pointer?
    fun archive_entry_hardlink_utf8(e: Pointer): Pointer?
    fun archive_entry_perm(e: Pointer): Int
    fun archive_entry_filetype(e: Pointer): Int
    fun archive_entry_size(e: Pointer): Long
    fun archive_entry_size_is_set(e: Pointer): Int
    fun archive_entry_mtime(e: Pointer): Long
    fun archive_entry_mtime_is_set(e: Pointer): Int
    fun archive_entry_is_data_encrypted(e: Pointer): Int
}

/** The libarchive that comes with the app or the system. */
object NativeArchives : ArchiveLibrary {
    private val lib: LibArchive by lazy {
        // Names in archives are turned into UTF-8 by way of the C library's idea of the language.
        runCatching {
            // 2 is LC_CTYPE there: how text is stored, and nothing else.
            if (isWindows) com.sun.jna.Function.getFunction("ucrtbase", "setlocale").invokePointer(arrayOf<Any>(2, ".UTF-8"))
            else com.sun.jna.Function.getFunction("c", "setlocale").invokePointer(arrayOf<Any>(0, "C.UTF-8"))
        }
        val file = if (isWindows) "archive.dll" else "libarchive.so.13"
        val own = System.getProperty("compose.application.resources.dir")?.let { java.io.File(it, file) }?.takeIf { it.exists() }?.path
        // Windows has an old one of its own, which is not for others.
        val names = if (isWindows) listOfNotNull(own) else listOfNotNull(own, file, "archive")
        names.firstNotNullOfOrNull { n -> try { Native.load(n, LibArchive::class.java) } catch (_: UnsatisfiedLinkError) { null } } ?: throw IOException("Archives can’t be read: libarchive is not installed.")
    }

    private val isWindows get() = org.folderworx.vfs.Location.isWindows

    override fun read(from: FileHandle, raw: Boolean, password: String?): ArchivePass = Pass(from, raw, password)

    private class Pass(private val handle: FileHandle, raw: Boolean, password: String?) : ArchivePass {
        private val a = lib.archive_read_new() ?: throw IOException("Archives can’t be read: there is not enough memory.")
        private var position = 0L
        private var failed: Exception? = null
        private var closed = false
        private val bytes = ByteArray(1 shl 17)
        private val block = Memory(bytes.size.toLong())
        private val chunk = Memory(1L shl 18)
        // Held here so that they are not cleaned up while libarchive still has them.
        private val onRead = LibArchive.Read { _, _, buffer ->
            guard(-1) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val n = handle.read(position, bytes, 0, bytes.size)
                if (n <= 0) 0 else { position += n; block.write(0, bytes, 0, n); buffer.value = block; n.toLong() }
            }
        }
        private val onSkip = LibArchive.Skip { _, _, n -> guard(0) { val to = minOf(position + n, handle.size()); (to - position).also { position = to } } }
        private val onSeek = LibArchive.Seek { _, _, offset, whence -> guard(FATAL.toLong()) { position = when (whence) { 0 -> offset; 1 -> position + offset; else -> handle.size() + offset }; position } }

        private fun guard(bad: Long, block: () -> Long): Long = try { block() } catch (e: Exception) { failed = e; lib.archive_set_error(a, 5, "%s", "read failed"); bad }

        init {
            try {
                lib.archive_read_support_filter_all(a)
                if (raw) lib.archive_read_support_format_raw(a) else lib.archive_read_support_format_all(a)
                lib.archive_read_set_read_callback(a, onRead)
                lib.archive_read_set_skip_callback(a, onSkip)
                lib.archive_read_set_seek_callback(a, onSeek)
                // Without this, even if there is nothing to pass on, opening crashes.
                lib.archive_read_set_callback_data(a, null)
                password?.let { lib.archive_read_add_passphrase(a, it.toByteArray() + 0) }
                check(lib.archive_read_open1(a))
            } catch (e: Exception) {
                close()
                throw e
            }
        }

        private fun check(r: Int) {
            failed?.let { throw it }
            // Warnings are not worth stopping for.
            if (r < WARN) throw ArchiveError(lib.archive_error_string(a).orEmpty())
        }

        override fun next(): ArchiveHeader? {
            val e = PointerByReference()
            val r = lib.archive_read_next_header(a, e)
            if (r == EOF) return null
            check(r)
            val entry = e.value
            val type = lib.archive_entry_filetype(entry) and 0xffff
            val encrypted = lib.archive_entry_is_data_encrypted(entry) != 0
            fun text(p: Pointer?) = p?.let { it.getByteArray(0, it.indexOf(0, 0).toInt()) }
            return ArchiveHeader(
                text(lib.archive_entry_pathname(entry)) ?: ByteArray(0), text(lib.archive_entry_pathname_utf8(entry))?.decodeToString(), type == DIR, type != DIR && type != REGULAR && type != 0,
                if (lib.archive_entry_size_is_set(entry) != 0) lib.archive_entry_size(entry) else -1,
                if (lib.archive_entry_mtime_is_set(entry) != 0) lib.archive_entry_mtime(entry) * 1000 else 0, encrypted,
                // libarchive can only decrypt ZIP.
                encrypted && lib.archive_format(a) and 0xff0000 != ZIP,
                (text(lib.archive_entry_symlink_utf8(entry)) ?: text(lib.archive_entry_symlink(entry)))?.decodeToString(),
                (text(lib.archive_entry_hardlink_utf8(entry)) ?: text(lib.archive_entry_hardlink(entry)))?.decodeToString(),
                type != DIR && lib.archive_entry_perm(entry) and 0b001_001_001 != 0,
            )
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = lib.archive_read_data(a, chunk, minOf(len.toLong(), chunk.size()))
            if (n < 0) check(minOf(n.toInt(), FAILED))
            if (n <= 0) return -1
            chunk.read(0, b, off, n.toInt())
            return n.toInt()
        }

        override fun close() { if (!closed) { closed = true; lib.archive_read_free(a) } }
    }

    private const val EOF = 1
    private const val WARN = -20
    private const val FAILED = -25
    private const val FATAL = -30
    private const val DIR = 0x4000
    private const val REGULAR = 0x8000
    private const val ZIP = 0x50000
}
