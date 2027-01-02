package org.folderworx.ui

import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import org.folderworx.vfs.NotFoundException
import org.folderworx.net.Typed
import androidx.lifecycle.ViewModel
import org.folderworx.AppGraph
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.folderworx.archive.ArchiveFileSystem
import org.folderworx.archive.ArchiveLocked
import org.folderworx.compare.SyncPlan
import org.folderworx.data.BUILT_IN
import org.folderworx.integration.Mime
import org.folderworx.net.ConnectionQuestion
import org.folderworx.net.GoogleKey
import org.folderworx.net.GoogleSignIn
import org.folderworx.net.Secrets
import org.folderworx.net.Server
import org.folderworx.ops.Moved
import org.folderworx.ops.Work
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileKind
import org.folderworx.vfs.Location
import org.folderworx.vfs.listAll
import java.io.IOException

/** What the browser is being used for. */
sealed interface Mode {
    data object Browse : Mode
    /** Another app asked for a file. */
    data class Pick(val types: List<String>, val multiple: Boolean) : Mode
    /** Files were shared to us and need a folder. */
    data class SaveHere(val count: Int) : Mode
}

data class Clipboard(val items: List<Location>, val cut: Boolean)

sealed interface Dialog {
    data class NewItem(val dir: Location) : Dialog
    data class Rename(val entry: Entry) : Dialog
    data class BatchRename(val entries: List<Entry>, val others: Set<String>) : Dialog
    data class ConfirmDelete(val entries: List<Entry>, val forGood: Boolean) : Dialog
    data class Properties(val entries: List<Entry>) : Dialog
    data class OpenWith(val entry: Entry, val apps: List<AppChoice>, val anyType: Boolean) : Dialog
    data class GoTo(val text: String) : Dialog
    data class ConfirmTransfer(val sources: List<Location>, val to: Location, val move: Boolean) : Dialog
    data object ViewOptions : Dialog
    data object Filters : Dialog
    data object Operations : Dialog
    data object EmptyTrash : Dialog
    data class ArchivePassword(val archive: Location, val wrong: Boolean, val then: () -> Unit) : Dialog
    data class NewZip(val entries: List<Entry>, val dir: Location) : Dialog
    data object CompareOptions : Dialog
    data object ConnectDevice : Dialog
    data class ForgetDevice(val id: String) : Dialog
    class ChooseTerminal(val apps: List<AppChoice>, val chosen: (AppChoice) -> Unit) : Dialog
    data class RemoveServer(val server: Server) : Dialog
    /** Without a [server] it is a new one, perhaps with an [address] already typed elsewhere. */
    data class EditServer(val server: Server?, val address: String = "") : Dialog
    data class GoogleDrive(val server: Server?, val note: String? = null) : Dialog
    data class Connection(val question: ConnectionQuestion, val retry: () -> Unit) : Dialog
}

/** Two folders being compared, and what came of it. */
class CompareJob(val left: Location, val right: Location, val byContent: Boolean)

data class Message(val text: String, val undo: Work? = null)

open class BrowserModel(val graph: AppGraph) : ViewModel() {
    private val internal get() = Place.Folder(graph.volumes.internal)
    var mode: Mode = Mode.Browse
        private set

    val tabs = mutableStateListOf<PaneModel>()
    var tab by mutableIntStateOf(0); private set
    var second by mutableStateOf<PaneModel?>(null); private set
    var secondActive by mutableStateOf(false)
    var clipboard by mutableStateOf<Clipboard?>(null)
    var dialog by mutableStateOf<Dialog?>(null)
    var settings by mutableStateOf(false)
    /** The search field has the keyboard. */
    var inSearch by mutableStateOf(false)
    var inAddress by mutableStateOf(false)
    val typing get() = inSearch || inAddress
    /** Goes up when the keyboard asks for the search field. */
    var searchAsked by mutableIntStateOf(0)
    /** Puts the keyboard into the search field at once, so that the letter that started it goes there. */
    var searchNow: () -> Unit = {}
    /** Something else is on top of the files. */
    /** Set while a menu is open: closes it. */
    var closeMenu by mutableStateOf<(() -> Unit)?>(null)
    val covered get() = closeMenu != null || dialog != null || settings || usageAt != null || comparing != null || graph.jobs.question.value != null
    val messages = MutableSharedFlow<Message>(extraBufferCapacity = 8)

    val pane: PaneModel get() = second?.takeIf { secondActive } ?: tabs[tab]
    val otherPane: PaneModel? get() = if (second == null) null else if (secondActive) tabs[tab] else second

    private var begun = false

    /** Called once the settings are known. */
    fun begin(m: Mode, place: Location?, trail: List<String>? = null) {
        val at = place?.let(graph.volumes::real)
        if (begun) {
            if (at != null) pane.go(Place.Folder(at))
            return
        }
        begun = true
        mode = m
        tabs += newPane(at?.let { Place.Folder(it) } ?: if (m is Mode.SaveHere) internal else PaneModel.start(graph))
        if (m is Mode.Browse && at == null) trail?.let(tabs[0]::restore)
        viewModelScope.launch { graph.jobs.changes.collect { dirs -> panes().forEach { it.changed(dirs) } } }
        viewModelScope.launch {
            graph.jobs.finished.collect { job ->
                val text = when {
                    job.failures.isNotEmpty() -> if (job.failures.size == 1) job.failures[0].reason else "${job.failures.size} items had problems."
                    job.state == org.folderworx.ops.JobState.CANCELLED -> "Cancelled"
                    job.work is Work.Trash -> "Moved to the trash"
                    job.work is Work.Copy -> "Copied" + skipped(job.skipped) + renamed(job.renamed)
                    job.work is Work.Move -> "Moved" + skipped(job.skipped) + renamed(job.renamed)
                    job.work is Work.Rename || job.work is Work.Restore -> if (job.undo != null) "Renamed" else "Restored"
                    job.work is Work.Custom -> (job.work as Work.Custom).done
                    else -> "Deleted"
                }
                if (text.isNotEmpty()) messages.tryEmit(Message(text, job.undo))
            }
        }
        viewModelScope.launch {
            graph.settings.prefs.map { Triple(it.showHidden, it.views, it.defaultView) }.distinctUntilChanged().collect {
                // graph.prefs is fed by the same flow; let it catch up first.
                kotlinx.coroutines.yield()
                panes().forEach { p -> p.prefsChanged() }
            }
        }
    }

    /** What [begin] needs to come back to the same place. */
    fun trail(): List<String> = tabs.getOrNull(tab)?.save().orEmpty()

    private fun renamed(n: Int) = if (n > 0) ". $n had a name that isn’t possible there, and got a similar one" else ""
    private fun skipped(n: Int) = if (n > 0) ", $n skipped" else ""
    fun panes() = tabs + listOfNotNull(second)

    private fun newPane(at: Place) = PaneModel(graph, viewModelScope, at, { q ->
        val again = { panes().filter { it.error != null }.forEach { it.refresh() } }
        if (q is ConnectionQuestion) dialog = Dialog.Connection(q, again)
        else if (q is ArchiveLocked) dialog = Dialog.ArchivePassword(q.archive, q.wrong, again)
    }) { e ->
        when (val m = mode) {
            is Mode.Pick -> m.types.any { Mime.matches(Mime.of(e.location.name), it) }
            else -> true
        }
    }

    // Tabs and panes

    fun addTab() {
        tabs += newPane(pane.place)
        tab = tabs.lastIndex
        secondActive = false
    }

    fun openTab(p: Place) { addTab(); pane.go(p) }

    /** In the other of the two folders. */
    fun openBeside(p: Place.Folder) {
        if (second == null) toggleTwoPanes()
        (if (secondActive) tabs[tab] else second!!).go(p)
    }

    fun closeOtherTabs(i: Int) { val keep = tabs[i]; for (t in tabs.toList()) if (t !== keep) closeTab(tabs.indexOf(t)) }

    /** Shows what is in the trash and asks. */
    fun askEmptyTrash() {
        val at = pane
        at.go(Place.Bin)
        at.selection = emptySet()
        viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow { at.loading }.first { !it }
            if (at.place == Place.Bin) if (at.trashed.isEmpty()) say("The trash is empty.") else dialog = Dialog.EmptyTrash
        }
    }

    fun showTab(i: Int) { tab = i; secondActive = false }

    fun closeTab(i: Int) {
        if (tabs.size == 1) return
        tabs.removeAt(i).close()
        if (tab >= i && tab > 0) tab--
    }

    fun toggleTwoPanes() {
        val s = second
        if (s == null) {
            if (pane.folder == null) pane.go(internal)
            second = newPane(pane.place)
        } else {
            if (secondActive) tabs[tab].go(s.place)
            s.close()
            second = null
            secondActive = false
        }
    }

    fun swapPanes() {
        val s = second ?: return
        val a = tabs[tab].place
        val b = s.place
        tabs[tab].go(b)
        s.go(a)
    }

    // Opening

    fun open(shell: Shell, e: Entry) {
        val m = mode
        when {
            e.isDir -> pane.go(Place.Folder(e.location))
            FileKind.isBrowsableArchive(e.location.name) && m !is Mode.Pick -> pane.go(Place.Folder(ArchiveFileSystem.root(e.location)))
            m is Mode.SaveHere -> Unit
            m is Mode.Pick -> if (m.multiple) pane.toggle(e.location) else unlocked(listOf(e.location)) { shell.deliver(listOf(e.location)) }
            else -> unlocked(listOf(e.location)) { viewModelScope.launch { openOutside(shell, e) } }
        }
    }

    /** Asks for an archive's password first, if one of these files needs it. */
    fun unlocked(files: List<Location>, then: () -> Unit) {
        val archive = files.firstOrNull { it.scheme == Location.ARCHIVE }?.let(ArchiveFileSystem::container)
        if (archive == null) then() else unlock(archive, then)
    }

    fun unlock(archive: Location, then: () -> Unit) {
        viewModelScope.launch {
            try {
                if (withContext(Dispatchers.IO) { graph.archives.needsPassword(archive) }) dialog = Dialog.ArchivePassword(archive, false, then) else then()
            } catch (e: IOException) {
                say(e.message ?: "The archive could not be read.")
            }
        }
    }

    fun tryPassword(d: Dialog.ArchivePassword, password: String) {
        graph.archives.setPassword(d.archive, password)
        viewModelScope.launch {
            val wrong = withContext(Dispatchers.IO) { runCatching { graph.archives.needsPassword(d.archive) }.getOrDefault(true) }
            if (wrong) {
                graph.archives.forgetPassword(d.archive)
                dialog = Dialog.ArchivePassword(d.archive, true, d.then)
            } else d.then()
        }
    }

    fun extractHere(archive: Location) {
        // An archive on this device, or on a server, is unpacked next to itself.
        val to = archive.parent ?: return
        if (!graph.vfs[to].writable) return say("Nothing can be stored next to this archive. Copy it to a folder first.")
        unlock(archive) { graph.jobs.start(Work.Custom("Extracting “${archive.name}”", listOf(to)) { graph.packing.extractAll(archive, to, it) }) }
        pane.selection = emptySet()
    }

    fun zip(entries: List<Entry>, dir: Location, name: String) {
        val file = if (name.lowercase().endsWith(".zip")) name else "$name.zip"
        unlocked(entries.map { it.location }) {
            graph.jobs.start(Work.Custom("Making “$file”", listOf(dir.child(file))) { graph.packing.zip(entries.map { it.location }, dir.child(file), it) })
        }
        pane.selection = emptySet()
    }

    /** The built-in editor. */
    fun openText(shell: Shell, e: Entry) {
        shell.openText(e.location)
        graph.scope.launch { graph.settings.addOpened(e.location) }
    }

    private suspend fun openOutside(shell: Shell, e: Entry) {
        val saved = graph.prefs.value?.openWith?.get(e.extension)
        if (saved != null && saved != BUILT_IN) {
            if (launch(shell, e, saved)) return
        }
        if (graph.platform.hasTextEditor && (saved == BUILT_IN || saved == null && FileKind.of(e) == FileKind.TEXT)) return openText(shell, e)
        val default = withContext(Dispatchers.IO) { graph.opener.systemDefault(e) }
        if (default != null && launch(shell, e, default)) return
        val apps = withContext(Dispatchers.IO) { graph.opener.choices(e) }
        if (apps.size == 1 && launch(shell, e, apps[0].id)) return
        chooseApp(e)
    }

    fun chooseApp(e: Entry, anyType: Boolean = false) {
        viewModelScope.launch {
            var any = anyType
            var apps = withContext(Dispatchers.IO) { graph.opener.choices(e, any) }
            if (apps.isEmpty() && !any) {
                any = true
                apps = withContext(Dispatchers.IO) { graph.opener.choices(e, true) }
            }
            dialog = Dialog.OpenWith(e, apps, any)
        }
    }

    fun launch(shell: Shell, e: Entry, app: String): Boolean {
        val ok = shell.open(e, app)
        if (ok) graph.scope.launch { graph.settings.addOpened(e.location) }
        return ok
    }

    private val hasTerminal get() = graph.platform.hasMouse
    /** Commands only work on this computer, and on servers that allow SSH. */
    fun hasTerminal(l: Location) = hasTerminal && (l.isLocal || l.scheme == Location.SFTP)

    /** Opens a folder for typing commands. */
    fun openTerminal(l: Location) {
        if (l.isLocal) return inTerminal { graph.opener.openTerminal(it, l.path) }
        graph.servers.find(l.authority)?.let { openSsh(it, l.path) }
    }

    fun openSsh(server: Server, path: String?) {
        if (graph.opener.hasSsh) inTerminal { graph.opener.openSsh(it, server, path) } else say("The program “ssh” is not installed on this computer.")
    }

    /** Asks which program to use the first time, or when that one is gone. */
    private fun inTerminal(start: (String) -> Boolean) {
        fun begin(app: AppChoice) { if (!start(app.id)) say("${app.label} did not start.") }
        viewModelScope.launch {
            val apps = withContext(Dispatchers.IO) { graph.opener.terminals().orEmpty() }
            val app = apps.find { it.id == graph.prefs.value?.terminal } ?: apps.singleOrNull()
            when {
                apps.isEmpty() -> say("No terminal program was found on this computer.")
                app != null -> begin(app)
                else -> dialog = Dialog.ChooseTerminal(apps) { a -> graph.scope.launch { graph.settings.setTerminal(a.id) }; begin(a) }
            }
        }
    }

    fun rememberApp(e: Entry, app: String) {
        if (e.extension.isNotEmpty()) graph.scope.launch { graph.settings.setOpenWith(e.extension, app) }
    }

    fun rememberBuiltIn(e: Entry) { graph.scope.launch { graph.settings.setOpenWith(e.extension, BUILT_IN) } }

    fun showInFolder(e: Entry, pane: PaneModel = this.pane) {
        val parent = e.location.parent ?: return
        pane.go(Place.Folder(parent))
        pane.selection = setOf(e.location)
    }

    // Managing

    fun clip(cut: Boolean) {
        val s = pane.selection.toList()
        if (s.isEmpty()) return
        clipboard = Clipboard(s, cut)
        graph.platform.offer(clipboard!!)
        pane.selection = emptySet()
        say(if (cut) "Ready to move ${items(s.size)}. Go to a folder and ${graph.platform.tap} Paste." else "Copied ${items(s.size)}. Go to a folder and ${graph.platform.tap} Paste.")
    }

    fun paste(into: Location? = pane.folder) {
        val to = into ?: return
        if (!graph.platform.hasMouse) return paste(clipboard ?: return, to)
        // Another program may have put files there just now. Asking it can take a moment.
        viewModelScope.launch { paste(withContext(Dispatchers.IO) { graph.platform.offered() } ?: clipboard ?: return@launch say("There are no files to paste."), to) }
    }

    private fun paste(c: Clipboard, to: Location) {
        transfer(c.items, to, c.cut)
        if (c.cut) { clipboard = null; graph.platform.offer(null) }
    }

    fun transfer(sources: List<Location>, to: Location, move: Boolean) {
        val (packed, plain) = sources.partition { it.scheme == Location.ARCHIVE }
        if (plain.isNotEmpty()) graph.jobs.start(if (move) Work.Move(plain, to) else Work.Copy(plain, to))
        // One pass through the archive for all of them, instead of one for each.
        packed.groupBy(ArchiveFileSystem::container).forEach { (archive, files) ->
            unlock(archive) {
                graph.jobs.start(Work.Custom("Extracting from “${archive.name}”", listOf(to)) { graph.packing.extractSome(archive, files.map { it.path }, to, it) })
            }
        }
        panes().forEach { it.selection = emptySet() }
    }

    /** Files from another app. Finding out about them can take a moment. */
    fun import(to: Location, files: () -> List<Location>) {
        viewModelScope.launch {
            val from = withContext(Dispatchers.IO) { files() }
            graph.jobs.start(Work.Copy(from, to))
        }
    }

    fun askDelete(entries: List<Entry>) {
        if (entries.isEmpty()) return
        val canTrash = entries.all { graph.trash.covers(it.location) }
        dialog = Dialog.ConfirmDelete(entries, !canTrash)
    }

    fun delete(entries: List<Entry>, forGood: Boolean) {
        val l = entries.map { it.location }
        graph.jobs.start(if (forGood) Work.Delete(l) else Work.Trash(l))
        pane.selection = emptySet()
    }

    fun askRename() {
        val s = pane.selected
        when {
            s.size == 1 -> dialog = Dialog.Rename(s[0])
            s.map { it.location.parent }.distinct().size > 1 -> say("Select files from one folder to rename them together.")
            s.isNotEmpty() -> viewModelScope.launch {
                val dir = s[0].location.parent!!
                val chosen = s.mapTo(HashSet()) { it.location }
                val others = withContext(Dispatchers.IO) {
                    buildSet { runCatching { graph.vfs.list(dir) { b -> b.forEach { if (it.location !in chosen) add(it.location.name) } } } }
                }
                dialog = Dialog.BatchRename(s, others)
            }
        }
    }

    fun rename(steps: List<Pair<Entry, String>>) {
        val moves = steps.filter { it.first.location.name != it.second }
            .map { (e, n) -> Moved(e.location, e.location.parent!!.child(n)) }
        if (moves.isNotEmpty()) graph.jobs.start(Work.Rename(moves))
        pane.selection = emptySet()
    }

    fun create(dir: Location, name: String, folder: Boolean) {
        viewModelScope.launch {
            try {
                val l = dir.child(name)
                withContext(Dispatchers.IO) {
                    val fs = graph.vfs[dir]
                    if (fs.stat(l) != null) throw IOException("“$name” already exists.")
                    if (folder) fs.mkdir(l) else fs.output(l).close()
                }
                graph.jobs.notifyChanged(setOf(l))
                pane.selection = setOf(l)
            } catch (e: IOException) {
                say(e.message ?: "That could not be created.")
            } catch (_: IllegalArgumentException) {
                say("That name can’t be used.")
            }
        }
    }

    // Full screens on top of the browser

    var usageAt by mutableStateOf<Location?>(null)
    var comparing by mutableStateOf<CompareJob?>(null)

    fun sync(plan: SyncPlan) {
        val target = nameOf(plan.to, this)
        graph.jobs.start(Work.Custom("Syncing to “$target”", listOf(plan.to)) { c ->
            plan.run(graph.vfs, c) { l ->
                if (graph.trash.covers(l)) graph.trash.put(l)
                else org.folderworx.ops.Transfer(graph.vfs, c).delete(listOf(l)).failures.firstOrNull()?.let { throw IOException(it.reason) }
            }
        })
    }

    // USB drives

    fun removeDrive(l: Location) {
        panes().filter { it.folder?.sameTree(l) == true }.forEach { it.go(Place.Home) }
        graph.platform.forgetDrive(l)
    }

    // Servers

    /** Without [secrets] the saved ones stay as they are. */
    fun saveServer(server: Server, secrets: Secrets?) {
        viewModelScope.launch {
            // The password store may want to be unlocked first, which takes as long as it takes.
            withContext(Dispatchers.IO) { runCatching { graph.servers.save(server, secrets) } }.onFailure { say(notKept(it)) }
            disconnect(server.id).join()
            openServer(server)
        }
    }

    /** The sign-in the browser is busy with. */
    var signIn by mutableStateOf<GoogleSignIn?>(null)
        private set
    private var signingIn: Job? = null

    /** [here] waits until the app is on screen again, as Android cuts off the network of apps that aren't. */
    fun signInToGoogle(existing: Server?, key: GoogleKey, browse: (String) -> Unit, here: suspend () -> Unit, failed: (String) -> Unit) {
        stopSignIn()
        signingIn = viewModelScope.launch {
            var s: GoogleSignIn? = null
            try {
                s = withContext(Dispatchers.IO) { GoogleSignIn(key, graph.drive.http) }
                signIn = s
                browse(s.url)
                val code = runInterruptible(Dispatchers.IO) { s.await() }
                here()
                val (tokens, who) = withContext(Dispatchers.IO) { s.exchange(code).let { it to graph.drive.owner(it.access) } }
                val old = existing ?: graph.servers.servers.value.find { it.scheme == Location.GDRIVE && it.user == who }
                val server = (old ?: Server(java.util.UUID.randomUUID().toString(), Location.GDRIVE, "", "www.googleapis.com", 443)).copy(label = who, user = who)
                dialog = null
                saveServer(server, Secrets(tokens.refresh!!, key.save()))
            } catch (e: IOException) {
                failed(e.message ?: "The sign-in did not work.")
            } finally {
                s?.close()
                if (signIn === s) signIn = null
            }
        }
    }

    fun stopSignIn() { signingIn?.cancel(); signIn?.close(); signIn = null }

    private fun disconnect(id: String) = graph.scope.launch(Dispatchers.IO) { graph.sftp.forget(id); graph.smb.forget(id); graph.ftp.forget(id); graph.dav.forget(id); graph.drive.forget(id) }

    fun removeServer(server: Server) {
        panes().filter { it.folder?.authority == server.id }.forEach { it.go(Place.Home) }
        graph.servers.remove(server.id)
        disconnect(server.id)
    }

    fun keepPassword(server: Server, password: String) {
        graph.scope.launch(Dispatchers.IO) {
            val key = graph.servers.stored(server.id)?.privateKey.orEmpty()
            runCatching { graph.servers.find(server.id)?.let { graph.servers.save(it, Secrets(password, key)) } }.onFailure { say(notKept(it)) }
        }
    }

    private fun notKept(e: Throwable) = "${e.message} The password is only kept until the app ends."

    fun openServer(server: Server) {
        val s = graph.servers.find(server.id) ?: return
        if (s.scheme == Location.SMB || s.start.isNotBlank()) {
            val to = Place.Folder(s.at(s.start))
            // Already there, perhaps with an error from before the server was edited.
            if (pane.place == to) pane.refresh()
            pane.go(to)
            return
        }
        // Only the server knows where its home folder is. Once it has said so, that is remembered.
        val at = pane
        viewModelScope.launch {
            try {
                say("Connecting to ${s.name}…")
                val home = withContext(Dispatchers.IO) { when (s.scheme) { Location.FTP -> graph.ftp.home(s.id); Location.DAV -> graph.dav.home(s.id); Location.GDRIVE -> graph.drive.home(s.id); else -> graph.sftp.home(s.id) } }
                graph.servers.find(s.id)?.let { graph.servers.save(it.copy(start = home.path), null) }
                at.go(Place.Folder(home))
            } catch (q: ConnectionQuestion) {
                dialog = Dialog.Connection(q) { openServer(s) }
            } catch (e: IOException) {
                say(e.message ?: "Could not connect to ${s.name}.")
            }
        }
    }

    /** Shows the other device next to this one. */
    fun openDevice(id: String) {
        val links = graph.links
        viewModelScope.launch {
            if (id !in links.up.value) say("Connecting to ${links.nameOf(id)}…")
            try {
                val root = org.folderworx.link.Links.at(id)
                val volumes = withContext(Dispatchers.IO) { graph.devices.listAll(root) }
                val there = Place.Folder(volumes.singleOrNull()?.location ?: root)
                if (mode !is Mode.Browse) { pane.go(there); return@launch }
                if (second == null) toggleTwoPanes()
                val one = tabs[tab]
                val two = second!!
                // Keep whichever side already shows something on this device.
                if (one.folder?.scheme == Location.PEER && two.folder?.scheme != Location.PEER) one.go(there)
                else { if (one.folder?.scheme == Location.PEER) one.go(internal); two.go(there) }
                secondActive = false
            } catch (e: IOException) {
                say(e.message ?: "Could not connect to ${links.nameOf(id)}.")
            }
        }
    }

    fun forgetDevice(id: String) {
        panes().filter { it.folder?.scheme == Location.PEER && it.folder?.authority == id }.forEach { it.go(Place.Home) }
        graph.scope.launch(Dispatchers.IO) { graph.links.forget(id) }
    }

    fun undo(work: Work) = graph.jobs.start(work)
    fun say(text: String) { messages.tryEmit(Message(text)) }

    fun toggleFavorite(l: Location) {
        val now = graph.prefs.value?.favorites.orEmpty()
        graph.scope.launch { graph.settings.setFavorites(if (l in now) now - l else now + l) }
        say(if (l in now) "Removed from favorites" else "Added to favorites")
    }

    /** A favorite can be a folder or a single file. */
    fun openFavorite(shell: Shell, l: Location) {
        viewModelScope.launch {
            // Whatever goes wrong here, the folder view explains it better.
            val e = withContext(Dispatchers.IO) { runCatching { graph.vfs.stat(l) }.getOrNull() }
            if (e == null || e.isDir) pane.go(Place.Folder(l)) else open(shell, e)
        }
    }

    /** Goes to a typed path or address. */
    fun goTo(text: String, at: PaneModel = pane) {
        val (l, server) = when (val t = Typed.parse(text, at.folder, graph.volumes.internal, graph.servers.servers.value)) {
            null -> return say("That is not a path or address this app understands.")
            is Typed.Unknown -> { at.address = null; dialog = Dialog.EditServer(null, t.address); return }
            is Typed.Start -> { at.address = null; return openServer(t.server) }
            is Typed.Folder -> graph.volumes.real(t.location).let { it to graph.servers.find(it.authority) }
        }
        viewModelScope.launch {
            try {
                if (server != null) say("Connecting to ${server.name}…")
                val e = withContext(Dispatchers.IO) { graph.vfs.stat(l) } ?: throw NotFoundException(l)
                at.address = null
                if (e.isDir) { if (at.place == Place.Folder(l)) at.refresh(); at.go(Place.Folder(l)) } else showInFolder(e, at)
            } catch (q: ConnectionQuestion) {
                dialog = Dialog.Connection(q) { goTo(text, at) }
            } catch (_: NotFoundException) {
                say("Nothing was found at ${l.path}.")
            } catch (e: IOException) {
                say(e.message ?: "${l.path} can’t be opened.")
            }
        }
    }

    /** Lets somebody type where to go. What is there now is selected, ready to be copied or replaced. */
    fun askAddress(at: PaneModel = pane, from: Location? = at.folder) {
        val text = from?.let { Typed.show(it, graph.servers.servers.value) }.orEmpty()
        if (graph.platform.hasMouse) at.address = TextFieldValue(text, TextRange(0, text.length)) else dialog = Dialog.GoTo(text)
    }
}
