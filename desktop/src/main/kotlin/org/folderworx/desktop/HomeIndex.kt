package org.folderworx.desktop

import org.folderworx.vfs.moveOver
import org.folderworx.search.FileIndex
import org.folderworx.search.Filter
import org.folderworx.search.NameQuery
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileKind
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import org.folderworx.vfs.localFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * The names of all files in some folders, made in the background, so that most searches are answered at once.
 * Hidden folders are left out; searching looks into those itself when they are wanted.
 */
class HomeIndex(private val vfs: Vfs, private val store: File, private val roots: () -> List<String>, private val favored: () -> List<String> = { emptyList() }) : FileIndex {
    /** Names one after the other, to take little memory even for a million files. Folders come before what is in them. */
    private class Table(var names: ByteArray = ByteArray(1 shl 16), var ends: IntArray = IntArray(1 shl 12), var parents: IntArray = IntArray(1 shl 12), var times: LongArray = LongArray(1 shl 12), var count: Int = 0) {
        fun add(name: ByteArray, parent: Int, time: Long): Int {
            val from = start(count)
            if (from + name.size > names.size) names = names.copyOf(maxOf(names.size * 2, from + name.size))
            if (count == ends.size) { ends = ends.copyOf(count * 2); parents = parents.copyOf(count * 2); times = times.copyOf(count * 2) }
            name.copyInto(names, from)
            ends[count] = from + name.size
            parents[count] = parent
            times[count] = time
            return count++
        }
        fun start(i: Int) = if (i == 0) 0 else ends[i - 1]
        fun name(i: Int) = String(names, start(i), ends[i] - start(i))
        /** Roots are kept with their whole path. */
        fun path(i: Int): String = if (parents[i] < 0) name(i) else path(parents[i]) + "/" + name(i)
    }

    @Volatile private var table = Table()
    @Volatile private var madeAt = 0L
    @Volatile private var working = false
    val size get() = table.count

    /** Uses the one from last time until a new one is ready. */
    fun load() {
        runCatching {
            DataInputStream(store.inputStream().buffered(1 shl 16)).use { i ->
                if (i.readInt() != VERSION) return
                val n = i.readInt()
                val t = Table(ByteArray(i.readInt()), IntArray(n), IntArray(n), LongArray(n), n)
                i.readFully(t.names)
                for (k in 0 until n) { t.ends[k] = i.readInt(); t.parents[k] = i.readInt(); t.times[k] = i.readLong() }
                table = t
            }
        }
    }

    /** Makes the list again if it is older than [age] milliseconds. Takes seconds, or longer on slow disks. */
    fun refresh(age: Long = 0) {
        synchronized(this) {
            if (working || madeAt != 0L && System.currentTimeMillis() - madeAt < age) return
            working = true
        }
        try {
            val t = Table()
            for (r in roots()) if (r != "/") scan(t, localFile(r).toPath())
            table = t
            madeAt = System.currentTimeMillis()
            runCatching { save(t) }
        } finally {
            working = false
        }
    }

    private fun scan(t: Table, root: Path) {
        val others = roots().map { localFile(it).toPath() }.filter { it != root }.toSet()
        val pending = ArrayDeque(listOf(root to t.add(Location.local(root.toString()).path.toByteArray(), -1, 0)))
        while (true) {
            val (dir, at) = pending.removeFirstOrNull() ?: return
            try {
                Files.newDirectoryStream(dir).use { s ->
                    for (p in s) {
                        val name = p.fileName.toString()
                        if (name.startsWith(".") || t.count >= LIMIT) continue
                        val a = runCatching { Files.readAttributes(p, kind, NOFOLLOW_LINKS) }.getOrNull() ?: continue
                        // Where Windows programs keep their own things.
                        if ((a as? java.nio.file.attribute.DosFileAttributes)?.isHidden == true) continue
                        val i = t.add(name.toByteArray(), at, if (a.isDirectory) -1 else a.lastModifiedTime().toMillis())
                        if (a.isDirectory && !a.isOther && name != "node_modules" && p !in others) pending.addLast(p to i)
                    }
                }
            } catch (_: IOException) {
                // Not ours to read.
            } catch (_: java.nio.file.DirectoryIteratorException) {
            }
        }
    }

    private fun save(t: Table) {
        store.parentFile.makePrivateFolder()
        val fresh = File(store.path + ".new")
        DataOutputStream(fresh.outputStream().buffered(1 shl 16)).use { o ->
            val bytes = t.start(t.count)
            o.writeInt(VERSION); o.writeInt(t.count); o.writeInt(bytes)
            o.write(t.names, 0, bytes)
            for (k in 0 until t.count) { o.writeInt(t.ends[k]); o.writeInt(t.parents[k]); o.writeLong(t.times[k]) }
        }
        fresh.moveOver(store)
    }

    override fun search(q: NameQuery, filter: Filter, hidden: Boolean, limit: Int): List<Entry> {
        val t = table
        val found = ArrayList<Entry>()
        for (i in 0 until t.count) {
            if (found.size >= limit || Thread.interrupted()) break
            if (t.parents[i] < 0) continue
            val name = t.name(i)
            if (!q.matches(name)) continue
            if (filter.kind != null && filter.kind != FileKind.FOLDER && t.times[i] < 0) continue
            // The list can be out of date, so the file itself has the last word.
            vfs.stat(Location.local(t.path(i)))?.let { if (filter.accepts(it)) found += it }
        }
        return found
    }

    /** The newest files in the folders where people keep things. Elsewhere, programs write all the time. */
    override fun recent(limit: Int): List<Entry> {
        val t = table
        val wanted = favored()
        // Folders come first in the table, so one pass is enough to know what is below a wanted one.
        val inside = BooleanArray(t.count)
        val best = java.util.PriorityQueue<Int>(compareBy { t.times[it] })
        for (i in 0 until t.count) {
            inside[i] = t.parents[i] >= 0 && inside[t.parents[i]] && t.name(t.parents[i]) !in noise || t.times[i] < 0 && t.path(i) in wanted
            if (!inside[i] || t.times[i] <= 0) continue
            if (best.size < limit * 2) best += i else if (t.times[i] > t.times[best.peek()] && FileKind.of(t.name(i)) != FileKind.OTHER) { best.poll(); best += i }
        }
        return best.sortedByDescending { t.times[it] }.filter { FileKind.of(t.name(it)) != FileKind.OTHER }.mapNotNull { vfs.stat(Location.local(t.path(it))) }.filter { !it.isDir && it.size > 0 }.take(limit)
    }

    private companion object {
        const val VERSION = 1
        val kind: Class<out BasicFileAttributes> = if (Location.isWindows) java.nio.file.attribute.DosFileAttributes::class.java else BasicFileAttributes::class.java
        const val LIMIT = 3_000_000
        val noise = setOf("node_modules", "build", "target", "__pycache__", "obj", "dist")
    }
}
