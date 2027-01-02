package org.folderworx.ops

import org.folderworx.net.ServerGone
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotFoundException
import org.folderworx.vfs.Vfs
import org.folderworx.vfs.moveOver
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/** The file on the server is not the one that was opened. [gone] if there is none at all any more. */
class Clash(val name: String, val gone: Boolean)
enum class Settle { REPLACE, KEEP_BOTH, LATER }

/**
 * Files from servers, for programs that only know files on this computer. Each gets a copy in [folder],
 * and whatever a program saves there goes back to where it came from.
 *
 * Nobody tells us when a program is done with a file, so copies are looked after until the app ends, and
 * again when it is back. One with changes that could not be sent stays until they are.
 */
class Borrowed(private val folder: File, private val vfs: Vfs, private val jobs: Jobs, private val rescue: () -> File, private val fitting: (String) -> String = { it }, private val failed: (name: String, why: String) -> Unit = { _, _ -> }, private val settle: (Clash) -> Settle) {
    private data class Stamp(val size: Long, val time: Long)

    private class Copy(val dir: File, val file: File, var of: Location) {
        /** What the server had when the two were last the same. */
        var there: Stamp? = null
        /** What was here then. */
        var here = Stamp(0, 0)
        /** Our own half sent file may be on the server. */
        var sending = false
        var fixed = false
        var used = System.currentTimeMillis()

        var seen: Stamp? = null
        var calm = 0
        var refused: Stamp? = null
        var busy = false
        var job = -1

        fun now() = Stamp(file.length(), file.lastModified())
        fun write() {
            val o = JSONObject().put("of", of.toString()).put("name", file.name).put("here", put(here)).put("sending", sending).put("fixed", fixed).put("used", used)
            there?.let { o.put("there", put(it)) }
            val fresh = File(dir, "$NOTE.new")
            fresh.writeText(o.toString())
            try { fresh.moveOver(File(dir, NOTE)) } catch (e: IOException) { throw IOException("The copy of “${of.name}” could not be stored.", e) }
        }
    }

    private val copies = ArrayList<Copy>()
    private fun all() = synchronized(copies) { copies.toList() }
    val isEmpty get() = synchronized(copies) { copies.isEmpty() }

    /** Brings the file here, unless it is here already, and hands it to [then]. */
    fun open(e: Entry, then: (File) -> Unit) = jobs.start(Work.Custom("Opening “${e.location.name}”", emptyList(), aside = true, done = "", again = true) { c ->
        then(fetch(e.location, c))
        Outcome(1, 0, emptyList(), emptyList(), emptyList())
    })

    private fun fetch(l: Location, control: Control): File {
        val now = vfs.stat(l) ?: throw NotFoundException(l)
        if (now.isDir) throw IOException("“${l.name}” is a folder.")
        val stamp = Stamp(now.size, now.modified)
        // One with changes still on their way is newer than what the server has.
        all().lastOrNull { it.of == l && it.file.exists() && (it.there == stamp || it.now() != it.here) }?.let { c ->
            synchronized(c) { c.used = System.currentTimeMillis(); c.write() }
            return c.file
        }
        folder.mkdirs()
        if (now.size > folder.usableSpace) throw IOException("Not enough free space on this computer for “${l.name}”.")
        val dir = File(folder, UUID.randomUUID().toString()).apply { mkdir() }
        try {
            val c = Copy(dir, File(dir, localName(fitting(l.name))), l)
            var got = 0L
            vfs[l].input(l).use { i ->
                c.file.outputStream().use { o ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        control.checkpoint()
                        val n = i.read(buffer)
                        if (n < 0) break
                        o.write(buffer, 0, n)
                        got += n
                        control.progress(Progress(l.name, 0, 1, got, now.size.coerceAtLeast(0)))
                    }
                }
            }
            // Sizes are not always known beforehand, for example for what Google converts on the way.
            if (now.size >= 0 && got != now.size) throw IOException("“${l.name}” did not arrive completely.")
            if (now.modified > 0) c.file.setLastModified(now.modified)
            c.there = stamp
            c.here = c.now()
            c.fixed = !vfs[l].canChange(l)
            // Programs then say so, instead of letting people change what can't be saved.
            if (c.fixed) c.file.setReadOnly()
            c.write()
            synchronized(copies) { copies += c }
            return c.file
        } catch (e: Exception) {
            clear(dir)
            throw e
        }
    }

    /** Looks once for anything that was saved. It counts when it stays the same from one look to the next, or at once if in a [hurry]. */
    fun look(hurry: Boolean = false) {
        for (c in all()) synchronized(c) {
            if (c.busy || c.fixed || !c.file.exists()) return@synchronized
            val now = c.now()
            if (now == c.here || now == c.refused) return@synchronized
            if (now == c.seen) c.calm++ else { c.seen = now; c.calm = 0 }
            // Many programs empty a file before they write it again.
            if (!hurry && c.calm < (if (now.size == 0L && c.here.size > 0) 6 else 1)) return@synchronized
            c.busy = true
            // Whatever went wrong before is being put right now.
            jobs.clear(c.job)
            c.job = jobs.start(Work.Custom("Saving “${c.of.name}”", listOf(c.of), aside = true, done = "Saved “${c.of.name}” on the server", again = true) { send(c, it) })
        }
    }

    private fun send(c: Copy, control: Control): Outcome {
        // Tried again after it was moved out of here.
        if (!c.file.exists()) return Outcome(0, 0, emptyList(), emptyList(), emptyList())
        val now = c.now()
        synchronized(c) { c.busy = true }
        try {
            control.checkpoint()
            val server = try { vfs.stat(c.of) } catch (e: ServerGone) { return moveOut(c) }
            if (!c.sending && server?.let { Stamp(it.size, it.modified) } != c.there) when (settle(Clash(c.of.name, server == null))) {
                Settle.LATER -> throw java.util.concurrent.CancellationException()
                Settle.KEEP_BOTH -> if (server != null) c.of = free(c.of)
                Settle.REPLACE -> Unit
            }
            synchronized(c) { c.sending = true; c.write() }
            // Into the file that is there, which so keeps its rights, its owner and whom it is shared with. If this breaks off, the copy here is still whole.
            var sent = 0L
            c.file.inputStream().use { i ->
                vfs[c.of].output(c.of, now.size).use { o ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        control.checkpoint()
                        val n = i.read(buffer)
                        if (n < 0) break
                        o.write(buffer, 0, n)
                        sent += n
                        control.progress(Progress(c.of.name, 0, 1, sent, now.size))
                    }
                }
            }
            val arrived = vfs.stat(c.of) ?: throw NotFoundException(c.of)
            if (sent != now.size || arrived.size != now.size) throw IOException("It did not arrive completely.")
            synchronized(c) {
                c.there = Stamp(arrived.size, arrived.modified)
                c.here = now
                c.sending = false
                c.refused = null
                c.write()
            }
            return Outcome(1, 0, emptyList(), emptyList(), listOf(c.of))
        } catch (e: IOException) {
            c.refused = now
            failed(c.of.name, e.message.orEmpty())
            throw IOException("“${c.of.name}” could not be saved on the server: ${e.message} Your changes are still on this computer. They are sent when you try again, save again, or next start the app.", e)
        } catch (e: java.util.concurrent.CancellationException) {
            c.refused = now
            throw e
        } finally {
            synchronized(c) { c.busy = false; c.seen = null }
        }
    }

    private fun free(l: Location) = generateSequence(2) { it + 1 }.map { l.parent!!.child(Transfer.numbered(l.name, it, false)) }.first { vfs.stat(it) == null }

    /** The server was removed from the list, so there is no way back. What was changed must not vanish with it. */
    private fun moveOut(c: Copy): Outcome {
        val dir = rescue().apply { mkdirs() }
        val to = (sequenceOf(c.file.name) + generateSequence(2) { it + 1 }.map { Transfer.numbered(c.file.name, it, false) }).map { File(dir, it) }.first { !it.exists() }
        c.file.copyTo(to)
        synchronized(copies) { copies -= c }
        clear(c.dir)
        return Outcome(0, 0, listOf(Failure(c.of, "The server of “${c.of.name}” is no longer in your list. Your changed version is in ${dir.name} as “${to.name}”.")), emptyList(), emptyList())
    }

    /** Takes up what was left from before. A program may still be open from then, so unchanged copies go only after two days. */
    fun load(now: Long = System.currentTimeMillis()) {
        for (d in folder.listFiles { f -> f.isDirectory }.orEmpty()) {
            if (all().any { it.dir == d }) continue
            val c = runCatching {
                val o = JSONObject(File(d, NOTE).readText())
                Copy(d, File(d, o.getString("name")), Location.parse(o.getString("of"))!!).apply {
                    there = o.optJSONObject("there")?.let(::stamp)
                    here = stamp(o.getJSONObject("here"))
                    sending = o.getBoolean("sending")
                    fixed = o.getBoolean("fixed")
                    used = o.getLong("used")
                }
            }.getOrNull()
            val finished = c != null && (c.fixed || !c.file.exists() || c.now() == c.here && !c.sending)
            when {
                // Without a note it never arrived completely. A young one may be arriving right now.
                c == null -> if (now - d.lastModified() > 3_600_000) clear(d)
                finished && now - c.used > 2 * 86_400_000L -> clear(d)
                else -> synchronized(copies) { copies += c }
            }
        }
    }

    private companion object {
        const val NOTE = ".folderworx"
        /** Windows does not delete files that are marked as read-only. */
        fun clear(dir: File) { dir.listFiles()?.forEach { it.setWritable(true) }; dir.deleteRecursively() }
        fun put(s: Stamp): JSONObject = JSONObject().put("size", s.size).put("time", s.time)
        fun stamp(o: JSONObject) = Stamp(o.getLong("size"), o.getLong("time"))

        /** Names can be longer on servers than on a disk here. */
        fun localName(name: String): String {
            if (name.toByteArray().size <= 240 && name != NOTE) return name
            val end = name.substringAfterLast('.', "").takeIf { it.length in 1..10 }?.let { ".$it" }.orEmpty()
            var n = name.removeSuffix(end).take(200)
            while (n.toByteArray().size > 200) n = n.dropLast(1)
            return n.trimStart('.') + end
        }
    }
}
