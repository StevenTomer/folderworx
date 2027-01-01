package org.folderworx.search

import org.folderworx.ops.Trash
import org.folderworx.vfs.Entry

/** A ready-made list of the files on this device. Fast, but it can lack hidden or brand-new files. */
interface FileIndex {
    fun search(q: NameQuery, filter: Filter, hidden: Boolean, limit: Int = 1000): List<Entry>
    /** The files that changed last. */
    fun recent(limit: Int): List<Entry>

    companion object {
        fun visible(path: String, hidden: Boolean) = "/${Trash.DIR}" !in path && (hidden || "/." !in path)
    }
}
