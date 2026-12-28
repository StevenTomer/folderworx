package org.folderworx.search

import android.content.ContentResolver
import android.content.Context
import android.os.Bundle
import android.provider.MediaStore
import org.folderworx.ops.Trash
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileKind
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs

/** Android's own list of the files on the device. Fast, but it can lack hidden or brand-new files. */
class DeviceIndex(private val context: Context, private val vfs: Vfs) {
    private val uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)

    private fun query(where: List<String>, args: List<String>, limit: Int, hidden: Boolean, accept: (String) -> Boolean): List<Entry> {
        val options = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, where.joinToString(" AND ").ifEmpty { null })
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args.toTypedArray())
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.MediaColumns.DATE_MODIFIED))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
        }
        val found = ArrayList<Entry>()
        @Suppress("DEPRECATION") // With all-files access the path is exactly what we want.
        val data = MediaStore.MediaColumns.DATA
        runCatching {
            context.contentResolver.query(uri, arrayOf(data), options, null)?.use { c ->
                while (c.moveToNext() && found.size < limit) {
                    val path = c.getString(0) ?: continue
                    if (!accept(path.substringAfterLast('/')) || !visible(path, hidden)) continue
                    // The index can be out of date, so the file itself has the last word.
                    vfs.stat(Location.local(path))?.let(found::add)
                }
            }
        }
        return found
    }

    fun search(q: NameQuery, filter: Filter, hidden: Boolean, limit: Int = 1000): List<Entry> {
        val name = MediaStore.MediaColumns.DISPLAY_NAME
        return query(
            q.literals.map { "$name LIKE ? ESCAPE '\\'" },
            q.literals.map { "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" },
            limit, hidden,
        ) { n -> q.matches(n) && (filter.kind == null || filter.kind == FileKind.FOLDER || matchesKind(filter.kind, n)) }
            .filter { filter.accepts(it) }
    }

    private fun matchesKind(kind: FileKind, name: String) = FileKind.of(name).let { it == kind || kind == FileKind.DOCUMENT && it == FileKind.TEXT }

    /** The newest files, leaving out app leftovers nobody opens. */
    fun recent(limit: Int): List<Entry> = query(
        listOf("${MediaStore.MediaColumns.SIZE} > 0"), emptyList(), limit, hidden = false,
    ) { FileKind.of(it) != FileKind.OTHER }.filter { !it.isDir && "/Android/" !in it.location.path }

    companion object {
        fun visible(path: String, hidden: Boolean) = "/${Trash.DIR}" !in path && (hidden || "/." !in path)
    }
}
