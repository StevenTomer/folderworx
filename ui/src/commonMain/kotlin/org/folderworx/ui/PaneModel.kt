package org.folderworx.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.folderworx.AppGraph
import org.folderworx.archive.ArchiveLocked
import org.folderworx.data.FolderView
import org.folderworx.net.ConnectionQuestion
import org.folderworx.ops.Trashed
import org.folderworx.search.FileIndex
import org.folderworx.search.Filter
import org.folderworx.search.NameQuery
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileKind
import org.folderworx.vfs.Location
import java.io.IOException

sealed interface Place {
    data object Home : Place
    data object Bin : Place
    data class Folder(val location: Location) : Place
}

enum class Where(val label: String) { HERE("In this folder"), BELOW("In subfolders"), ELSEWHERE("Elsewhere on this device") }

data class Hit(val entry: Entry, val where: Where)

/** One folder view: where it is, what it shows, what is selected, and how it got there. */
class PaneModel(private val graph: AppGraph, private val scope: CoroutineScope, start: Place, private val onQuestion: (IOException) -> Unit = {}, private val accepts: (Entry) -> Boolean = { true }) {
    var place by mutableStateOf(start); private set
    /** Sorted and filtered, ready to show. */
    var entries by mutableStateOf<List<Entry>>(emptyList()); private set
    var total by mutableStateOf(0); private set
    var loading by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set

    var query by mutableStateOf(""); private set
    var filter by mutableStateOf(Filter()); private set
    var hits by mutableStateOf<List<Hit>>(emptyList()); private set
    var searching by mutableStateOf(false); private set
    var searchNote by mutableStateOf<String?>(null); private set

    var selection by mutableStateOf<Set<Location>>(emptySet())
    var view by mutableStateOf(FolderView()); private set
    var recent by mutableStateOf<List<Entry>>(emptyList()); private set
    var trashed by mutableStateOf<List<Trashed>>(emptyList()); private set

    private var all: List<Entry> = emptyList()
    // Observable, because the Back button must know at once whether there is somewhere to go.
    private val history = androidx.compose.runtime.mutableStateListOf<Place>()
    private val future = androidx.compose.runtime.mutableStateListOf<Place>()
    val scroll = HashMap<Place, Pair<Int, Int>>()

    private var loadJob: Job? = null
    private var searchJob: Job? = null
    private var showJob: Job? = null
    private var stopWatch: (() -> Unit)? = null
    private var observed: Job? = null

    val folder get() = (place as? Place.Folder)?.location
    /** Without a history, Back climbs to the folder above, and from the top to the start screen. */
    val canGoBack get() = history.isNotEmpty() || above() != null
    val canGoForward get() = future.isNotEmpty()
    /** Searching, or a filter used on the start screen, shows results instead of the place itself. */
    val showsHits get() = query.isNotBlank() || place == Place.Home && filter.active
    val selected: List<Entry>
        get() = selection.let { s -> if (s.isEmpty()) emptyList() else visible().filter { it.location in s } }

    fun visible(): List<Entry> = when {
        showsHits -> hits.map { it.entry }
        place == Place.Home -> recent
        else -> entries
    }

    init { load() }

    private fun prefs() = graph.prefs.value

    fun go(to: Place, remember: Boolean = true) {
        if (to == place) {
            clearSearch()
            return
        }
        if (remember) {
            history.add(place)
            future.clear()
        }
        moveTo(to)
    }

    private fun moveTo(to: Place) {
        place = to
        selection = emptySet()
        stopSearch()
        query = ""
        filter = Filter()
        hits = emptyList()
        all = emptyList()
        entries = emptyList()
        total = 0
        load()
    }

    fun back(): Boolean {
        when {
            selection.isNotEmpty() -> selection = emptySet()
            query.isNotEmpty() || filter.active -> clearSearch()
            else -> {
                val to = if (history.isNotEmpty()) history.removeAt(history.lastIndex) else above() ?: return false
                future.add(place)
                moveTo(to)
            }
        }
        return true
    }

    fun forward() {
        if (future.isEmpty()) return
        val to = future.removeAt(future.lastIndex)
        history.add(place)
        moveTo(to)
    }

    private fun above(): Place? {
        val at = when (val p = place) {
            Place.Home -> return null
            Place.Bin -> return Place.Home
            is Place.Folder -> p.location
        }
        // The app was set to start here, so this is where it ends.
        if (at == prefs()?.startFolder) return null
        if (graph.volumes.volumeOf(at)?.location == at) return Place.Home
        val up = if (at.scheme == Location.ARCHIVE && at.isRoot) org.folderworx.archive.ArchiveFileSystem.container(at).parent else at.parent
        return up?.let { Place.Folder(it) } ?: Place.Home
    }

    /** Where this pane is and how it got there, to pick up again after Android has closed the app. */
    fun save(): ArrayList<String> = (history.takeLast(50) + place).mapTo(ArrayList()) {
        when (it) { Place.Home -> "home"; Place.Bin -> "bin"; is Place.Folder -> it.location.toString() }
    }

    fun restore(saved: List<String>) {
        val places = saved.mapNotNull { if (it == "home") Place.Home else if (it == "bin") Place.Bin else Location.parse(it)?.let { l -> Place.Folder(l) } }
        if (places.isEmpty()) return
        history.clear()
        history += places.dropLast(1)
        if (places.last() != place) moveTo(places.last())
    }

    /** Refreshing because somebody asked for it, which has to show even if nothing has changed. */
    var refreshing by mutableStateOf(false); private set

    /** What is being typed in place of the path, if anything. */
    var address by mutableStateOf<androidx.compose.ui.text.input.TextFieldValue?>(null)

    fun pull() {
        refreshing = true
        refresh()
        val job = loadJob
        scope.launch {
            // Local folders are read in no time; without a moment's wait it would look as if nothing had happened.
            delay(400)
            job?.join()
            refreshing = false
        }
    }

    fun refresh() {
        load(quiet = error == null)
        if (showsHits) search()
    }

    private fun load(quiet: Boolean = false) {
        loadJob?.cancel()
        val at = place
        error = null
        view = prefs()?.viewFor(folder) ?: FolderView()
        watch((at as? Place.Folder)?.location)
        if (!quiet) loading = true
        loadJob = scope.launch {
            try {
                when (at) {
                    Place.Home -> recent = withContext(Dispatchers.IO) { recentFiles() }
                    Place.Bin -> trashed = withContext(Dispatchers.IO) { graph.trash.list() }
                    is Place.Folder -> {
                        val found = ArrayList<Entry>()
                        var shownAt = 0L
                        runInterruptible(Dispatchers.IO) {
                            graph.vfs.list(at.location) { batch ->
                                if (Thread.interrupted()) throw InterruptedException()
                                found += batch
                                val now = System.nanoTime()
                                if (!quiet && now - shownAt > 300_000_000) {
                                    shownAt = now
                                    val sofar = found.toList()
                                    scope.launch { if (place == at && loading) { all = sofar; show() } }
                                }
                            }
                        }
                        all = found
                        val there = found.mapTo(HashSet()) { it.location }
                        if (!showsHits) selection = selection.filterTo(HashSet()) { it in there }
                        show()
                    }
                }
            } catch (e: IOException) {
                if (e is ConnectionQuestion || e is ArchiveLocked) onQuestion(e)
                error = e.message ?: "This folder could not be opened."
                all = emptyList()
                show()
            } finally {
                if (isActive) loading = false
            }
        }
    }

    private fun recentFiles(): List<Entry> {
        val p = prefs()
        val opened = p?.opened.orEmpty().take(30).filter { it.location.isLocal }
            .mapNotNull { o -> graph.vfs.stat(o.location)?.let { it to o.at } }
        val changed = graph.index.recent(40).map { it to it.modified }
        return (opened + changed).sortedByDescending { it.second }.map { it.first }.distinctBy { it.location }
            .filter { !it.isDir && accepts(it) }.take(40)
    }

    private fun show() {
        showJob?.cancel()
        val source = all
        val f = filter
        val v = view
        val hidden = prefs()?.showHidden ?: false
        showJob = scope.launch {
            val shown = withContext(Dispatchers.Default) {
                source.filter { e ->
                    (hidden || !e.isHidden) && (e.isDir || accepts(e)) &&
                        // Folders stay, so a filter never blocks the way further down.
                        (e.isDir && f.kind != null || f.accepts(e))
                }.sortedWith(v.sort.comparator())
            }
            total = shown.size
            entries = shown
        }
    }

    fun changeView(v: FolderView) {
        view = v
        show()
        folder?.let { graph.scope.launch { graph.settings.setView(it, v) } }
    }

    fun prefsChanged() {
        view = prefs()?.viewFor(folder) ?: view
        if (place is Place.Folder) show()
    }

    // Search

    fun type(text: String) {
        query = text
        selection = emptySet()
        search()
    }

    fun changeFilter(f: Filter) {
        filter = f
        selection = emptySet()
        if (showsHits) search() else {
            stopSearch()
            hits = emptyList()
        }
        show()
    }

    fun clearSearch() {
        query = ""
        filter = Filter()
        hits = emptyList()
        stopSearch()
        show()
    }

    fun stopSearch() {
        searchJob?.cancel()
        searching = false
        searchNote = null
    }

    private fun search() {
        searchJob?.cancel()
        searchNote = null
        if (!showsHits) {
            hits = emptyList()
            searching = false
            return
        }
        val q = NameQuery(query)
        val f = filter
        val here = folder
        val hidden = prefs()?.showHidden ?: false
        val current = all
        searching = true
        searchJob = scope.launch {
            val found = LinkedHashMap<Location, Hit>()
            val order = compareBy<Hit> { it.where }.thenBy { if (q.isEmpty) 0 else q.rank(it.entry.name) }
                .thenByDescending { it.entry.modified }.thenBy(Sort_) { it.entry }
            suspend fun publish() {
                val sorted = withContext(Dispatchers.Default) { found.values.toList().sortedWith(order).take(LIMIT) }
                hits = sorted
            }
            fun wanted(e: Entry) = (hidden || !e.isHidden) && q.matches(e.name) && f.accepts(e) && (e.isDir || accepts(e))
            fun place(e: Entry) = when {
                here == null || !here.contains(e.location) -> Where.ELSEWHERE
                e.location.parent == here -> Where.HERE
                else -> Where.BELOW
            }
            try {
                current.filter(::wanted).forEach { found[it.location] = Hit(it, Where.HERE) }
                publish()
                delay(120) // Still typing? Then this search is already out of date.
                if (here == null || here.isLocal) {
                    withContext(Dispatchers.IO) { graph.index.search(q, f, hidden) }.filter(::wanted)
                        .forEach { found.putIfAbsent(it.location, Hit(it, place(it))) }
                    publish()
                }
                if (here != null && !here.isLocal && q.literals.isNotEmpty()) {
                    val job = coroutineContext[Job]!!
                    withContext(Dispatchers.IO) {
                        // Only a head start; what it misses is found below.
                        try {
                            graph.vfs[here].search(here, q.literals) { e ->
                                job.ensureActive()
                                if (wanted(e)) scope.launch { if (job.isActive && found.putIfAbsent(e.location, Hit(e, place(e))) == null) publish() }
                            }
                        } catch (_: java.io.IOException) { }
                    }
                }
                // The index can miss files, so look for ourselves too: this folder first, then the rest.
                val roots = listOfNotNull(here) +
                    if (here == null || here.isLocal) graph.volumes.roots().map { Location.local(it) }.filter { it != here } else emptyList()
                for (root in roots) {
                    var shownAt = System.nanoTime()
                    val fresh = ArrayList<Hit>()
                    val job = coroutineContext[Job]!!
                    withContext(Dispatchers.IO) {
                        graph.vfs.walk(root, stay = true) { e ->
                            job.ensureActive()
                            // The current folder has just been searched as the first root.
                            if (here != null && root != here && e.location == here) return@walk false
                            if (wanted(e)) synchronized(fresh) { fresh += Hit(e, place(e)) }
                            if (System.nanoTime() - shownAt > 400_000_000) {
                                shownAt = System.nanoTime()
                                val more = synchronized(fresh) { fresh.toList().also { fresh.clear() } }
                                if (more.isNotEmpty()) scope.launch {
                                    if (job.isActive) {
                                        more.forEach { found.putIfAbsent(it.entry.location, it) }
                                        publish()
                                    }
                                }
                            }
                            (hidden || !e.isHidden) && FileIndex.visible(e.location.path, true) && !e.location.path.endsWith("/Android/data") && !e.location.path.endsWith("/Android/obb")
                        }
                    }
                    fresh.forEach { found.putIfAbsent(it.entry.location, it) }
                    publish()
                }
                if (found.size > LIMIT) searchNote = "Showing the first $LIMIT of ${found.size}. Type more to narrow it down."
            } finally {
                if (isActive) searching = false
            }
        }
    }

    fun up() { above()?.let(::go) }

    // Selection

    /** The list on screen, for the keyboard, and where the last click or key was. */
    var grid: androidx.compose.foundation.lazy.grid.LazyGridState? = null
    var cursor: Location? = null
    var anchor: Location? = null
    fun reveal(index: Int) { scope.launch { grid?.scrollToItem(index) } }

    fun toggle(l: Location) { selection = if (l in selection) selection - l else selection + l }
    fun selectAll() { selection = visible().mapTo(HashSet()) { it.location } }

    // Changes made by other apps show up by themselves.
    private fun watch(l: Location?) {
        stopWatch?.invoke()
        stopWatch = null
        if (l == null || !l.isLocal) return
        stopWatch = graph.platform.watch(l.path) {
            scope.launch {
                observed?.cancel()
                observed = scope.launch {
                    delay(500)
                    if (folder == l) load(quiet = true)
                }
            }
        }
    }

    fun changed(dirs: Set<Location>) {
        val f = folder
        if (f == null || f in dirs) load(quiet = true)
        if (showsHits) {
            val now = hits
            scope.launch {
                val left = withContext(Dispatchers.IO) { now.filter { h -> !h.entry.location.isLocal || graph.vfs.stat(h.entry.location) != null } }
                if (hits === now) hits = left
            }
        }
    }

    fun close() {
        stopWatch?.invoke()
        loadJob?.cancel()
        searchJob?.cancel()
    }

    companion object {
        private const val LIMIT = 2000
        private val Sort_ = org.folderworx.vfs.Sort.byName
        fun start(graph: AppGraph): Place = graph.prefs.value?.startFolder?.let { Place.Folder(it) } ?: Place.Home
        fun isMedia(kind: FileKind) = kind == FileKind.IMAGE || kind == FileKind.VIDEO
    }
}
