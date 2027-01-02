package org.folderworx.ops

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class JobState { WAITING, RUNNING, PAUSED, DONE, FAILED, CANCELLED }

sealed interface Work {
    data class Copy(val sources: List<Location>, val to: Location) : Work
    data class Move(val sources: List<Location>, val to: Location) : Work
    data class Trash(val sources: List<Location>) : Work
    data class Delete(val sources: List<Location>) : Work
    data class EmptyTrash(val items: List<Trashed>) : Work
    data class Restore(val items: List<Trashed>) : Work
    data class Rename(val steps: List<Moved>) : Work
    /** Anything else that takes a while: extracting, making an archive, syncing. */
    /** [aside]: does not wait for other work. [done]: what is said when it went well, if anything. [again]: can simply be tried again. */
    class Custom(val title: String, val touches: List<Location>, val aside: Boolean = false, val done: String = "Done", val again: Boolean = false, val run: (Control) -> Outcome) : Work
}

data class Job(
    val id: Int,
    val work: Work,
    val title: String,
    val state: JobState = JobState.WAITING,
    val progress: Progress = Progress(),
    val bytesPerSecond: Long = 0,
    val failures: List<Failure> = emptyList(),
    val skipped: Int = 0,
    val renamed: Int = 0,
    /** Puts everything back, when that is possible. */
    val undo: Work? = null,
    val pauseReason: String? = null,
) {
    val active get() = state == JobState.WAITING || state == JobState.RUNNING || state == JobState.PAUSED
}

class Question(val source: Entry, val existing: Entry, val several: Boolean, private val answer: CompletableFuture<Decision?>) {
    /** Null cancels the whole operation. */
    fun reply(d: Decision?) { answer.complete(d) }
}

/** What the jobs need from the system they run on. */
interface JobsHome {
    /** Called while something is running for longer than a moment. */
    fun stayOn()
    /** Files on this device that are new, changed or gone. */
    fun changed(paths: List<String>)
}

/** Runs file operations one after another, outliving the screens that start them. */
class Jobs(private val system: JobsHome, private val scope: CoroutineScope, private val vfs: Vfs, private val trash: Trash) {
    private val _jobs = MutableStateFlow<List<Job>>(emptyList())
    val jobs: StateFlow<List<Job>> = _jobs
    private val _question = MutableStateFlow<Question?>(null)
    val question: StateFlow<Question?> = _question

    /** Folders whose contents changed. */
    val changes = MutableSharedFlow<Set<Location>>(extraBufferCapacity = 64)
    /** Finished jobs, for a short message with Undo. */
    val finished = MutableSharedFlow<Job>(extraBufferCapacity = 16)

    private val ids = AtomicInteger()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "file work") }
    private val aside = Executors.newCachedThreadPool { Thread(it, "small file work").apply { isDaemon = true } }
    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private val paused = HashSet<Int>()
    private val cancelled = HashSet<Int>()

    private fun edit(id: Int, change: (Job) -> Job) = _jobs.update { list -> list.map { if (it.id == id) change(it) else it } }

    fun start(work: Work): Int {
        val id = ids.incrementAndGet()
        _jobs.update { it + Job(id, work, title(work)) }
        (if (work is Work.Custom && work.aside) aside else worker).execute { run(id, work) }
        // Most work is over at once. Only what lasts needs a notification.
        scope.launch {
            delay(700)
            if (_jobs.value.any { it.id == id && it.active }) system.stayOn()
        }
        return id
    }

    private fun title(w: Work): String {
        fun what(l: List<Location>) = if (l.size == 1) "“${l[0].name}”" else "${l.size} items"
        fun place(l: Location) = l.name.ifEmpty { "/" }
        return when (w) {
            is Work.Copy -> "Copying ${what(w.sources)} to ${place(w.to)}"
            is Work.Move -> "Moving ${what(w.sources)} to ${place(w.to)}"
            is Work.Trash -> "Moving ${what(w.sources)} to the trash"
            is Work.Delete -> "Deleting ${what(w.sources)}"
            is Work.EmptyTrash -> "Emptying the trash"
            is Work.Restore -> "Restoring ${what(w.items.map { it.original })}"
            is Work.Rename -> "Renaming ${what(w.steps.map { it.before })}"
            is Work.Custom -> w.title
        }
    }

    fun pause(id: Int, reason: String? = null) = lock.withLock {
        paused += id
        edit(id) { if (it.active) it.copy(state = JobState.PAUSED, pauseReason = reason) else it }
    }

    fun resume(id: Int) {
        lock.withLock {
            paused -= id
            edit(id) { if (it.state == JobState.PAUSED) it.copy(state = JobState.RUNNING, pauseReason = null) else it }
            wake.signalAll()
        }
        system.stayOn()
    }

    fun cancel(id: Int) {
        lock.withLock {
            cancelled += id
            paused -= id
            wake.signalAll()
        }
        _question.value?.reply(null)
    }

    fun pauseAll(reason: String) = _jobs.value.filter { it.active }.forEach { pause(it.id, reason) }
    /** Takes a finished one off the list. */
    fun clear(id: Int) = _jobs.update { l -> l.filter { it.id != id || it.active } }
    fun clearFinished() = _jobs.update { l -> l.filter { it.active } }

    fun retry(job: Job) {
        val failed = job.failures.map { it.location }.distinct()
        _jobs.update { l -> l.filter { it.id != job.id } }
        when (val w = job.work) {
            is Work.Copy -> regroup(w.sources, failed, w.to).forEach { (to, s) -> start(Work.Copy(s, to)) }
            is Work.Move -> regroup(w.sources, failed, w.to).forEach { (to, s) -> start(Work.Move(s, to)) }
            else -> start(w)
        }
    }

    /** A file that failed deep inside a folder goes to the matching place inside the destination. */
    private fun regroup(sources: List<Location>, failed: List<Location>, to: Location) = failed.mapNotNull { f ->
        val top = sources.firstOrNull { it.contains(f) } ?: return@mapNotNull null
        val steps = f.path.removePrefix(top.path).split('/').filter { it.isNotEmpty() }
        val dir = if (steps.isEmpty()) to else steps.dropLast(1).fold(to.child(top.name)) { d, s -> d.child(s) }
        dir to f
    }.groupBy({ it.first }, { it.second })

    private inner class JobControl(val id: Int, val several: Boolean) : Control {
        private var last = 0L
        private var markTime = System.nanoTime()
        private var markBytes = 0L
        private var speed = 0L

        override fun checkpoint() = lock.withLock {
            while (id in paused && id !in cancelled) wake.await()
            if (id in cancelled) throw CancellationException()
        }

        override fun progress(p: Progress) {
            val now = System.nanoTime()
            if (now - last < 100_000_000 && p.files < p.totalFiles) return
            last = now
            if (now - markTime > 1_000_000_000) {
                speed = ((p.bytes - markBytes) * 1_000_000_000.0 / (now - markTime)).toLong().coerceAtLeast(0)
                markTime = now
                markBytes = p.bytes
            }
            edit(id) { it.copy(progress = p, bytesPerSecond = speed) }
        }

        override fun conflict(source: Entry, existing: Entry): Decision {
            val answer = CompletableFuture<Decision?>()
            _question.value = Question(source, existing, several, answer)
            try {
                checkpoint()
                return answer.get() ?: throw CancellationException()
            } catch (e: ExecutionException) {
                throw IOException(e.cause)
            } finally {
                _question.value = null
            }
        }
    }

    private fun run(id: Int, work: Work) {
        val sources = when (work) {
            is Work.Copy -> work.sources
            is Work.Move -> work.sources
            else -> emptyList()
        }
        val control = JobControl(id, sources.size > 1 || sources.any { runCatching { vfs.stat(it)?.isDir }.getOrNull() == true })
        var undo: Work? = null
        var result: Outcome? = null
        var state = JobState.DONE
        var problem: String? = null
        try {
            control.checkpoint()
            edit(id) { it.copy(state = JobState.RUNNING) }
            result = when (work) {
                is Work.Copy -> Transfer(vfs, control).copy(work.sources, work.to)
                is Work.Move -> Transfer(vfs, control).move(work.sources, work.to).also { o ->
                    if (o.moved.isNotEmpty() && o.failures.isEmpty()) undo = Work.Rename(o.moved.map { Moved(it.now, it.before) }.asReversed())
                }
                is Work.Delete -> Transfer(vfs, control).delete(work.sources)
                is Work.Trash -> each(work.sources, { it }, control) { trash.put(it) }.let { (o, items) ->
                    if (items.isNotEmpty()) undo = Work.Restore(items)
                    o
                }
                is Work.Restore -> each(work.items, { it.original }, control) { trash.restore(it) }.first
                is Work.EmptyTrash -> each(work.items, { it.original }, control) {
                    val o = Transfer(vfs, control).delete(listOf(it.entry.location))
                    o.failures.firstOrNull()?.let { f -> throw IOException(f.reason) }
                    trash.tidy(it)
                }.first
                is Work.Rename -> rename(work.steps, control).also { o ->
                    if (o.moved.isNotEmpty()) undo = Work.Rename(o.moved.map { Moved(it.now, it.before) }.asReversed())
                }
                is Work.Custom -> work.run(control)
            }
            if (result.failures.isNotEmpty()) state = JobState.FAILED
        } catch (_: CancellationException) {
            state = JobState.CANCELLED
        } catch (e: Exception) {
            state = JobState.FAILED
            problem = e.message ?: e.javaClass.simpleName
        }
        val failures = result?.failures.orEmpty() + listOfNotNull(problem?.let { Failure(sources.firstOrNull() ?: Location.local("/"), it) })
        edit(id) { it.copy(state = state, failures = failures, skipped = result?.skipped ?: 0, renamed = result?.renamed ?: 0, undo = undo) }
        lock.withLock { paused -= id; cancelled -= id }
        announce(work, result)
        _jobs.value.find { it.id == id }?.let(finished::tryEmit)
        // Done is done. Only failures stay listed.
        if (state != JobState.FAILED) _jobs.update { l -> l.filter { it.id != id } }
    }

    private fun <T, R> each(items: List<T>, at: (T) -> Location, control: Control, step: (T) -> R): Pair<Outcome, List<R>> {
        val failures = ArrayList<Failure>()
        val results = ArrayList<R>()
        items.forEachIndexed { i, item ->
            control.checkpoint()
            control.progress(Progress(at(item).name, i, items.size))
            try {
                results += step(item)
            } catch (e: IOException) {
                failures += Failure(at(item), e.message ?: "Unknown error")
            }
        }
        return Outcome(results.size, 0, failures, emptyList(), emptyList()) to results
    }

    /** Renames in two rounds, so names can be swapped or shifted within the group. */
    private fun rename(steps: List<Moved>, control: Control): Outcome {
        val now = steps.mapTo(HashSet()) { it.before }
        val clash = steps.size > 1 && steps.any { it.now in now && it.now != it.before }
        if (!clash) {
            val (o, done) = each(steps, { it.before }, control) { s ->
                val fs = vfs[s.now]
                try {
                    if (!s.before.sameTree(s.now)) throw IOException()
                    fs.rename(s.before, s.now)
                } catch (e: IOException) {
                    // Undoing a move between volumes has to copy the data back.
                    if (s.before.parent == s.now.parent || fs.stat(s.now) != null) throw e
                    val r = Transfer(vfs, control).move(listOf(s.before), s.now.parent!!)
                    r.failures.firstOrNull()?.let { throw IOException(it.reason) }
                    val got = r.moved.singleOrNull()?.now ?: throw IOException("“${s.before.name}” could not be moved back.")
                    if (got != s.now) fs.rename(got, s.now)
                }
                s
            }
            return o.copy(moved = done)
        }
        val held = steps.mapIndexed { i, s -> Moved(s.before.parent!!.child(".fwx-rename-$i-${s.before.name}"), s.now) }
        val (first, ok) = each(steps.indices.toList(), { steps[it].before }, control) { i ->
            vfs[steps[i].before].rename(steps[i].before, held[i].before)
            i
        }
        val failures = ArrayList(first.failures)
        val moved = ArrayList<Moved>()
        for (i in ok) try {
            vfs[held[i].now].rename(held[i].before, held[i].now)
            moved += steps[i]
        } catch (e: IOException) {
            failures += Failure(steps[i].before, e.message ?: "Unknown error")
            runCatching { vfs[held[i].before].rename(held[i].before, steps[i].before) }
        }
        return Outcome(moved.size, 0, failures, moved, emptyList())
    }

    /** Tells open folders and Android's file index what changed. */
    private fun announce(work: Work, result: Outcome?) {
        val touched = HashSet<Location>()
        fun add(l: Location) { touched += l }
        when (work) {
            is Work.Copy -> { result?.created?.forEach(::add); add(work.to) }
            is Work.Move -> { work.sources.forEach(::add); result?.moved?.forEach { add(it.now) }; add(work.to) }
            is Work.Trash -> work.sources.forEach(::add)
            is Work.Delete -> work.sources.forEach(::add)
            is Work.Restore -> work.items.forEach { add(it.original) }
            is Work.EmptyTrash -> work.items.forEach { add(it.original) }
            is Work.Rename -> work.steps.forEach { add(it.before); add(it.now) }
            is Work.Custom -> work.touches.forEach(::add)
        }
        notifyChanged(touched)
    }

    fun notifyChanged(touched: Set<Location>) {
        changes.tryEmit(touched.flatMapTo(HashSet()) { listOfNotNull(it, it.parent) })
        val local = touched.filter { it.isLocal }.map { it.path }
        if (local.isNotEmpty()) system.changed(local)
    }
}

/** How far along, out of 1000. */
val Progress.fraction: Int
    get() = when {
        totalBytes > 0 -> (bytes * 1000 / totalBytes).toInt().coerceIn(0, 1000)
        totalFiles > 0 -> files * 1000 / totalFiles
        else -> 0
    }
