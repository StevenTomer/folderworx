package org.folderworx.ops

import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location
import java.io.File

/** Something in the trash. [holder] is where the trash keeps what it knows about it. */
data class Trashed(val id: String, val original: Location, val deletedAt: Long, val entry: Entry, val holder: File)

/** Where deleted local files wait, so that deleting is instant and can be undone. */
interface Trash {
    /** Whether a file can go to the trash from there. */
    fun covers(l: Location): Boolean
    fun put(l: Location): Trashed
    fun list(): List<Trashed>
    /** Puts it back where it was, under a new name if that one has been taken since. */
    fun restore(t: Trashed): Location
    /** Forgets about it after its content has been restored or deleted. */
    fun tidy(t: Trashed)

    companion object {
        /** The folder on each Android volume. */
        const val DIR = ".FolderWorX-Trash"
    }
}
