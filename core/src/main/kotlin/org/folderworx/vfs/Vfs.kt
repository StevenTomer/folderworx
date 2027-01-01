package org.folderworx.vfs

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Finds the file system for a location. */
class Vfs {
    private val byScheme = ConcurrentHashMap<String, FileSystem>()

    fun register(scheme: String, fs: FileSystem) = apply { byScheme[scheme] = fs }

    operator fun get(location: Location): FileSystem =
        byScheme[location.scheme] ?: throw IOException("Unknown kind of location: ${location.scheme}")

    fun stat(l: Location) = this[l].stat(l)
    fun list(l: Location, onBatch: (List<Entry>) -> Unit) = this[l].list(l, onBatch)

    /** Visits everything below [root]. Links are reported but not entered. [visit] returns false to skip a folder. With [stay], other disks are left out. */
    fun walk(root: Location, stay: Boolean = false, onError: (Location, Exception) -> Unit = { _, _ -> }, visit: (Entry) -> Boolean) {
        val pending = ArrayDeque(listOf(root))
        while (true) {
            val dir = pending.removeFirstOrNull() ?: return
            try {
                this[dir].list(dir) { batch ->
                    for (e in batch) if (visit(e) && e.isDir && !e.isLink && (!stay || this[e.location].belongs(e.location))) pending.addLast(e.location)
                }
            } catch (e: IOException) {
                onError(dir, e)
            }
        }
    }
}
