package org.folderworx.ops

import org.folderworx.vfs.Entry
import org.folderworx.vfs.ExistsException
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotFoundException
import org.folderworx.vfs.Vfs
import org.folderworx.vfs.listAll
import java.io.IOException
import java.util.concurrent.CancellationException

enum class Resolution(val label: String) {
    KEEP_BOTH("Keep both"), REPLACE("Replace"), REPLACE_OLDER("Replace if newer"), SKIP("Skip")
}

data class Decision(val resolution: Resolution, val forAll: Boolean = false)

data class Failure(val location: Location, val reason: String)

/** A step that can be taken back: the thing now at [now] used to be at [before]. */
data class Moved(val before: Location, val now: Location)

data class Progress(
    val current: String = "",
    val files: Int = 0,
    val totalFiles: Int = 0,
    val bytes: Long = 0,
    val totalBytes: Long = 0,
)

/** How a running operation talks to whoever started it. */
interface Control {
    /** Called often. Waits while paused and throws [CancellationException] once cancelled. */
    fun checkpoint() {}
    fun progress(p: Progress) {}
    /** Something with the same name is already there. Blocks until answered. */
    fun conflict(source: Entry, existing: Entry): Decision = Decision(Resolution.SKIP)
}

data class Outcome(val done: Int, val skipped: Int, val failures: List<Failure>, val moved: List<Moved>, val created: List<Location>, /** How many got another name, as theirs is not possible there. */ val renamed: Int = 0)

/**
 * Copies, moves and deletes, across any mix of file systems.
 *
 * Two promises: a file under its real name is always complete, because data goes to a temporary
 * name first; and a move removes the source only after the copy is there with the right size.
 */
class Transfer(private val vfs: Vfs, private val control: Control) {
    private var progress = Progress()
    private var done = 0
    private var skipped = 0
    private var renamed = 0
    private val failures = ArrayList<Failure>()
    private val moved = ArrayList<Moved>()
    private val created = ArrayList<Location>()
    private var standing: Resolution? = null

    private fun outcome() = Outcome(done, skipped, failures, moved, created, renamed)

    fun copy(sources: List<Location>, destination: Location) = transfer(sources, destination, move = false)
    fun move(sources: List<Location>, destination: Location) = transfer(sources, destination, move = true)

    private fun transfer(sources: List<Location>, destination: Location, move: Boolean): Outcome {
        val entries = sources.mapNotNull { l -> attempt(l) { vfs.stat(l) ?: throw NotFoundException(l) } }
        // Renaming within one place moves no data, so there is nothing to add up first.
        if (!(move && sources.all { it.sameTree(destination) })) measure(entries)
        else progress = progress.copy(totalFiles = entries.size)
        for (e in entries) {
            control.checkpoint()
            attempt(e.location) {
                if (e.isDir && e.location.contains(destination)) throw IOException("A folder can’t go inside itself.")
                val top = move && e.location.parent == destination
                if (top) skipped++ else transferInto(e, destination, move, isTop = true)
            }
        }
        return outcome()
    }

    private fun measure(entries: List<Entry>) {
        var files = 0
        var bytes = 0L
        fun add(e: Entry) {
            files++
            bytes += maxOf(0, e.size)
        }
        for (e in entries) {
            add(e)
            if (e.isDir && !e.isLink) vfs.walk(e.location) { control.checkpoint(); add(it); true }
            progress = progress.copy(totalFiles = files, totalBytes = bytes)
            control.progress(progress)
        }
    }

    /** Returns true when [source] has fully arrived (and, for a move, is gone from where it was). */
    private fun transferInto(source: Entry, destination: Location, move: Boolean, isTop: Boolean): Boolean {
        control.checkpoint()
        progress = progress.copy(current = source.location.name)
        control.progress(progress)
        val from = source.location
        val there = vfs[destination]
        val fits = there.fitting(from.name)
        if (fits != from.name) renamed++
        var target = destination.child(fits)
        val asLink = source.isLink && from.isLocal && target.isLocal && there.linksAsLinks
        val asFolder = source.isDir && !asLink
        var existing = there.stat(target)
        var replace = false

        if (existing != null) {
            val duplicate = target == from
            if (!duplicate && asFolder && existing.isDir) return merge(source, target, move)
            val r = if (duplicate) Resolution.KEEP_BOTH else decide(source, existing)
            when {
                r == Resolution.SKIP || r == Resolution.REPLACE_OLDER && source.modified <= existing.modified + TIME_SLACK -> {
                    skipped++
                    return false
                }
                // A file never replaces a folder, nor the other way round.
                r == Resolution.KEEP_BOTH || asFolder != existing.isDir -> {
                    target = freeName(target, source.isDir)
                    existing = null
                }
                else -> replace = true
            }
        }

        if (move && from.sameTree(target)) {
            try {
                if (replace) replacing(target) { there.rename(from, target) } else there.rename(from, target)
                finished(source, target, isTop, wasMove = true, undoable = !replace)
                return true
            } catch (e: NotFoundException) {
                throw e
            } catch (e: ExistsException) {
                throw e
            } catch (_: IOException) {
                // Another volume or share: copy, then delete.
            }
        }

        if (asLink) {
            if (replace) replacing(target) { there.copyLink(from, target) } else there.copyLink(from, target)
            if (move) vfs[from].delete(from, false)
            finished(source, target, isTop, move, undoable = !replace)
            return true
        }
        if (source.isDir) {
            if (source.isLink) throw IOException("Links to folders are not copied.")
            there.mkdir(target)
            if (isTop) created += target
            val all = children(source, target, move)
            if (move && all) {
                vfs[from].delete(from, true)
                if (isTop) moved += Moved(from, target)
            }
            count(0)
            return all
        }

        copyFile(source, target, replace)
        if (move) vfs[from].delete(from, false)
        finished(source, target, isTop, move, undoable = !replace)
        return true
    }

    private fun merge(source: Entry, target: Location, move: Boolean): Boolean {
        val all = children(source, target, move)
        if (move && all) vfs[source.location].delete(source.location, true)
        count(0)
        return all
    }

    private fun children(source: Entry, target: Location, move: Boolean): Boolean {
        var all = true
        for (child in vfs[source.location].listAll(source.location)) {
            if (attempt(child.location) { transferInto(child, target, move, isTop = false) } != true) all = false
        }
        attempt(target) { vfs[target].setModified(target, source.modified) }
        return all
    }

    private fun finished(source: Entry, target: Location, isTop: Boolean, wasMove: Boolean, undoable: Boolean) {
        done++
        progress = progress.copy(files = progress.files + 1)
        control.progress(progress)
        if (!isTop) return
        if (wasMove && undoable) moved += Moved(source.location, target) else if (!wasMove) created += target
    }

    private fun count(bytes: Long) {
        progress = progress.copy(files = progress.files + 1, bytes = progress.bytes + bytes)
        control.progress(progress)
    }

    private fun decide(source: Entry, existing: Entry): Resolution {
        standing?.let { return it }
        val d = control.conflict(source, existing)
        if (d.forAll) standing = d.resolution
        return d.resolution
    }

    private fun copyFile(source: Entry, target: Location, replace: Boolean) {
        val from = source.location
        val fs = vfs[target]
        fs.freeSpace(target.parent!!)?.let { free ->
            if (free in 0 until source.size) throw IOException("Not enough free space for “${from.name}”.")
        }
        val part = target.copy(path = target.parent!!.child(partName(target.name)).path)
        val before = progress.bytes
        try {
            fs.stat(part)?.let { fs.delete(part, false) }
            val onServer = from.sameTree(target) && fs.copyWithin(from, part)
            var copied = source.size
            if (!onServer) {
                copied = 0
                vfs[from].input(from).use { input ->
                    fs.output(part, source.size).use { output ->
                        val buffer = ByteArray(BUFFER)
                        while (true) {
                            control.checkpoint()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            copied += n
                            progress = progress.copy(bytes = before + copied)
                            control.progress(progress)
                        }
                    }
                }
            }
            val expected = vfs.stat(from)?.size ?: throw NotFoundException(from)
            val arrived = fs.stat(part)?.size
            // Files handed over by other apps may not say how big they are.
            if (arrived != copied || expected >= 0 && copied != expected) throw IOException("“${from.name}” did not copy completely.")
            if (from.isLocal && target.isLocal) attempt(part, quiet = true) { fs.copyRights(from, part) }
            if (source.modified > 0) attempt(part, quiet = true) { fs.setModified(part, source.modified) }
            if (replace) replacing(target) { fs.rename(part, target) } else fs.rename(part, target)
            progress = progress.copy(bytes = before + copied)
        } catch (e: Exception) {
            runCatching { fs.delete(part, false) }
            throw e
        }
    }

    /** Sets the old file aside while [put] puts the new one in place, and brings it back if that fails. */
    private fun replacing(target: Location, put: () -> Unit) {
        val fs = vfs[target]
        val aside = freeName(target.parent!!.child(".${target.name}.fwxold"), false)
        fs.rename(target, aside)
        try {
            put()
        } catch (e: Exception) {
            fs.rename(aside, target)
            throw e
        }
        fs.delete(aside, false)
    }

    private fun freeName(wanted: Location, isDir: Boolean): Location {
        val fs = vfs[wanted]
        return generateSequence(2) { it + 1 }
            .map { wanted.parent!!.child(numbered(wanted.name, it, isDir)) }
            .first { fs.stat(it) == null }
    }

    /** Deletes for good. */
    fun delete(targets: List<Location>): Outcome {
        progress = progress.copy(totalFiles = targets.size)
        for (l in targets) {
            attempt(l) {
                val e = vfs.stat(l) ?: throw NotFoundException(l)
                if (e.isDir && !e.isLink && vfs[l].discard(l) || deleteTree(e)) done++
            }
            count(0)
        }
        return outcome()
    }

    private fun deleteTree(e: Entry): Boolean {
        control.checkpoint()
        progress = progress.copy(current = e.location.name)
        control.progress(progress)
        val realDir = e.isDir && !e.isLink
        var all = true
        if (realDir) for (child in vfs[e.location].listAll(e.location)) {
            if (attempt(child.location) { deleteTree(child) } != true) all = false
        }
        if (all) vfs[e.location].delete(e.location, realDir)
        return all
    }

    /** Runs one step; a failure is noted and the rest goes on. Cancelling always gets through. */
    private fun <T> attempt(at: Location, quiet: Boolean = false, block: () -> T): T? = try {
        block()
    } catch (e: IOException) {
        if (!quiet) failures += Failure(at, e.message ?: "Unknown error")
        null
    }

    companion object {
        private const val BUFFER = 256 * 1024
        /** FAT cards store times to 2 seconds. */
        const val TIME_SLACK = 2000L

        fun partName(name: String) = ".$name.fwxpart"
        fun isPart(name: String) = name.startsWith(".") && name.endsWith(".fwxpart")

        /** "photo.jpg" becomes "photo (2).jpg". */
        fun numbered(name: String, n: Int, isDir: Boolean): String {
            val dot = if (isDir) -1 else name.lastIndexOf('.')
            return if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
        }
    }
}
