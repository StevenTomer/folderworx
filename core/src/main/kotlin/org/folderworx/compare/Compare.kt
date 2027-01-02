package org.folderworx.compare

import org.folderworx.ops.Control
import org.folderworx.ops.Decision
import org.folderworx.ops.Failure
import org.folderworx.ops.Outcome
import org.folderworx.ops.Progress
import org.folderworx.ops.Resolution
import org.folderworx.ops.Transfer
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import org.folderworx.vfs.listAll
import java.io.IOException
import java.io.InputStream

enum class Difference(val label: String) {
    ONLY_LEFT("Only in the first"), ONLY_RIGHT("Only in the second"), LEFT_NEWER("Newer in the first"),
    RIGHT_NEWER("Newer in the second"), DIFFERENT("Different"), SAME("Same")
}

/** One file or folder found on either side. [path] is relative, without a leading "/". */
data class Pairing(val path: String, val left: Entry?, val right: Entry?, val difference: Difference)

data class Compared(val pairs: List<Pairing>, val failures: List<Failure>)

class Compare(private val vfs: Vfs, private val control: Control) {
    private val pairs = ArrayList<Pairing>()
    private val failures = ArrayList<Failure>()
    private var files = 0

    fun run(left: Location, right: Location, byContent: Boolean, hidden: Boolean): Compared {
        // Some drives and servers can't keep a file's date, so there only the size counts.
        val times = vfs[left].keepsTimes(left) && vfs[right].keepsTimes(right)
        folder(left, right, "", byContent, hidden, times)
        return Compared(pairs, failures)
    }

    private fun list(dir: Location, hidden: Boolean) =
        vfs[dir].listAll(dir).filter { (hidden || !it.isHidden) && !it.location.name.startsWith(".FolderWorX-Trash") }.associateBy { it.location.name }

    private fun folder(left: Location, right: Location, prefix: String, byContent: Boolean, hidden: Boolean, times: Boolean) {
        control.checkpoint()
        val (l, r) = try {
            list(left, hidden) to list(right, hidden)
        } catch (e: IOException) {
            // A folder that can't be read must not look like an empty one, or a sync could delete its twin.
            if (prefix.isEmpty()) throw e
            failures += Failure(left, e.message ?: "Could not be read.")
            return
        }
        for (name in (l.keys + r.keys).sortedWith(String.CASE_INSENSITIVE_ORDER)) {
            control.checkpoint()
            val a = l[name]
            val b = r[name]
            val path = prefix + name
            control.progress(Progress(path, ++files))
            val d = when {
                b == null -> Difference.ONLY_LEFT
                a == null -> Difference.ONLY_RIGHT
                a.isDir != b.isDir -> Difference.DIFFERENT
                a.isDir -> {
                    if (!a.isLink && !b.isLink) folder(a.location, b.location, "$path/", byContent, hidden, times)
                    continue
                }
                else -> files(a, b, byContent, times)
            }
            pairs += Pairing(path, a, b, d)
        }
    }

    private fun files(a: Entry, b: Entry, byContent: Boolean, times: Boolean): Difference {
        val apart = a.modified - b.modified
        val close = !times || apart in -Transfer.TIME_SLACK..Transfer.TIME_SLACK
        if (byContent && a.size == b.size) return try {
            if (sameContent(a.location, b.location)) Difference.SAME else if (close) Difference.DIFFERENT else newer(apart)
        } catch (e: IOException) {
            failures += Failure(a.location, e.message ?: "Could not be read.")
            Difference.DIFFERENT
        }
        return if (close) (if (a.size == b.size) Difference.SAME else Difference.DIFFERENT) else newer(apart)
    }

    private fun newer(apart: Long) = if (apart > 0) Difference.LEFT_NEWER else Difference.RIGHT_NEWER

    private fun sameContent(a: Location, b: Location): Boolean = vfs[a].input(a).use { x ->
        vfs[b].input(b).use { y ->
            val p = ByteArray(1 shl 17)
            val q = ByteArray(1 shl 17)
            while (true) {
                control.checkpoint()
                val n = fill(x, p)
                if (n != fill(y, q)) return false
                if (n == 0) return true
                for (i in 0 until n) if (p[i] != q[i]) return false
            }
            @Suppress("UNREACHABLE_CODE") true
        }
    }

    private fun fill(s: InputStream, b: ByteArray): Int {
        var n = 0
        while (n < b.size) {
            val got = s.read(b, n, b.size - n)
            if (got < 0) break
            n += got
        }
        return n
    }
}

enum class Action(val label: String) { ADD("Copy"), REPLACE("Replace"), REMOVE("Delete") }
data class Step(val path: String, val action: Action, val source: Entry?, val target: Entry?)

/** One-way: makes [to] like the other side. Nothing on the source side is ever touched. */
class SyncPlan(val from: Location, val to: Location, val steps: List<Step>) {
    companion object {
        fun make(c: Compared, left: Location, right: Location, toRight: Boolean, deleteExtras: Boolean, overwriteNewer: Boolean): SyncPlan {
            val steps = c.pairs.mapNotNull { p ->
                val s = if (toRight) p.left else p.right
                val t = if (toRight) p.right else p.left
                val targetNewer = p.difference == if (toRight) Difference.RIGHT_NEWER else Difference.LEFT_NEWER
                when {
                    p.difference == Difference.SAME -> null
                    s == null -> if (deleteExtras) Step(p.path, Action.REMOVE, null, t) else null
                    t == null -> Step(p.path, Action.ADD, s, null)
                    // A folder on one side and a file on the other needs a person to look at it.
                    s.isDir != t.isDir -> null
                    targetNewer && !overwriteNewer -> null
                    else -> Step(p.path, Action.REPLACE, s, t)
                }
            }
            return if (toRight) SyncPlan(left, right, steps) else SyncPlan(right, left, steps)
        }
    }

    /** [remove] deletes one entry, or puts it in the trash where there is one. */
    fun run(vfs: Vfs, control: Control, remove: (Location) -> Unit): Outcome {
        val failures = ArrayList<Failure>()
        var done = 0
        val bytes = steps.sumOf { it.source?.size ?: 0 }
        var copied = 0L
        for (s in steps) {
            control.checkpoint()
            val target = s.path.split('/').fold(to) { l, n -> l.child(vfs[to].fitting(n)) }
            val inner = object : Control {
                override fun checkpoint() = control.checkpoint()
                override fun progress(p: Progress) = control.progress(p.copy(files = done, totalFiles = steps.size, bytes = copied + p.bytes, totalBytes = maxOf(bytes, copied + p.bytes)))
                override fun conflict(source: Entry, existing: Entry) = Decision(if (s.action == Action.REPLACE) Resolution.REPLACE else Resolution.SKIP)
            }
            try {
                if (s.action == Action.REMOVE) remove(target) else {
                    val o = Transfer(vfs, inner).copy(listOf(s.source!!.location), target.parent!!)
                    failures += o.failures
                    if (o.skipped > 0) failures += Failure(target, "Something with this name has appeared in the meantime.")
                    copied += s.source.size
                }
                done++
            } catch (e: IOException) {
                failures += Failure(target, e.message ?: "Unknown error")
            }
        }
        return Outcome(done, 0, failures, emptyList(), listOf(to))
    }
}
