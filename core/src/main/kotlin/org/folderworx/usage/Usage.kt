package org.folderworx.usage

import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import java.util.PriorityQueue

data class Weight(val entry: Entry, val bytes: Long, val files: Int)

/** Adds up a folder tree once, so moving around in it afterwards takes no time. */
class Usage(private val vfs: Vfs, val root: Location) {
    private class Sum(var bytes: Long = 0, var files: Int = 0)

    private val sums = HashMap<String, Sum>()
    private val children = HashMap<String, ArrayList<Entry>>()
    private val biggest = PriorityQueue<Entry>(compareBy { it.size })
    @Volatile var files = 0; private set
    @Volatile var bytes = 0L; private set
    @Volatile var unreadable = 0; private set

    fun scan(checkpoint: () -> Unit) {
        sums[root.path] = Sum()
        vfs.walk(root, true, { _, _ -> unreadable++ }) { e ->
            checkpoint()
            val parent = e.location.parent!!.path
            // Many small files would fill the memory. Their total is still counted.
            if (e.isDir || e.size >= SMALL) children.getOrPut(parent) { ArrayList() } += e
            if (e.isDir) sums.getOrPut(e.location.path) { Sum() } else {
                files++
                bytes += e.size
                var up: String? = parent
                while (up != null) {
                    sums.getOrPut(up) { Sum() }.let { it.bytes += e.size; it.files++ }
                    up = if (up == root.path) null else up.substringBeforeLast('/').ifEmpty { "/" }
                }
                if (e.size > 0) {
                    biggest += e
                    if (biggest.size > 200) biggest.poll()
                }
            }
            true
        }
    }

    fun of(dir: Location): Weight = (sums[dir.path] ?: Sum()).let { Weight(Entry(dir, true), it.bytes, it.files) }

    /** Largest first. */
    fun inside(dir: Location): List<Weight> = children[dir.path].orEmpty()
        .map { e -> if (e.isDir) sums[e.location.path].let { Weight(e, it?.bytes ?: 0, it?.files ?: 0) } else Weight(e, e.size, 1) }
        .sortedByDescending { it.bytes }

    /** What the files too small to list add up to. */
    fun smallFiles(dir: Location): Long = of(dir).bytes - inside(dir).sumOf { it.bytes }

    fun largest(): List<Entry> = biggest.sortedByDescending { it.size }

    private companion object { const val SMALL = 4096 }
}
