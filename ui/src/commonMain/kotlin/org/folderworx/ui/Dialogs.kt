package org.folderworx.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material3.Icon
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.folderworx.data.Layout
import org.folderworx.data.Prefs
import org.folderworx.integration.Mime
import org.folderworx.ops.Decision
import org.folderworx.ops.JobState
import org.folderworx.ops.RenamePlan
import org.folderworx.ops.Resolution
import org.folderworx.ops.fraction
import org.folderworx.ops.Work
import org.folderworx.search.Age
import org.folderworx.search.SizeRange
import org.folderworx.vfs.shownPath
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location
import org.folderworx.vfs.Sort
import org.folderworx.vfs.SortBy
import java.security.MessageDigest

@Composable
fun Dialogs(model: BrowserModel, prefs: Prefs, shell: Shell) {
    val close = { model.dialog = null }
    when (val d = model.dialog) {
        null -> Unit
        is Dialog.NewItem -> NewItemDialog(model, d, close)
        is Dialog.Rename -> NameDialog("Rename", d.entry.location.name, "Rename", !d.entry.isDir, close) { model.rename(listOf(d.entry to it)) }
        is Dialog.BatchRename -> BatchRenameDialog(model, d, close)
        is Dialog.ConfirmDelete -> DeleteDialog(model, d, close)
        is Dialog.Properties -> PropertiesDialog(model, d.entries, close)
        is Dialog.OpenWith -> OpenWithDialog(model, d, shell, close)
        is Dialog.ChooseTerminal -> TerminalDialog(d, close)
        is Dialog.GoTo -> GoToDialog(model, d.text, close)
        is Dialog.ConfirmTransfer -> TransferDialog(model, d, close)
        Dialog.ViewOptions -> ViewDialog(model, close)
        Dialog.Filters -> FilterDialog(model.pane, close)
        Dialog.Operations -> OperationsDialog(model, close)
        is Dialog.ArchivePassword -> {
            var password by remember(d) { mutableStateOf("") }
            Ask(
                "Password for “${d.archive.name}”", if (d.wrong) "That password does not fit." else "Files in this archive are protected.", "Open", close,
                content = {
                    OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth().padding(top = 8.dp).typeHere(), label = { Text("Password") }, singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { close(); model.tryPassword(d, password) }))
                },
            ) { model.tryPassword(d, password) }
        }
        is Dialog.NewZip -> NameDialog("Compress ${items(d.entries.size)}", (d.entries.singleOrNull()?.location?.name?.substringBeforeLast('.')?.ifEmpty { null } ?: d.dir.name.ifEmpty { "Archive" }) + ".zip", "Create", true, close) { model.zip(d.entries, d.dir, it) }
        Dialog.CompareOptions -> CompareOptionsDialog(model, close)
        Dialog.ConnectDevice -> model.graph.platform.DeviceDialog(model, close)
        is Dialog.ForgetDevice -> Ask(
            "Forget “${model.graph.links.nameOf(d.id)}”?", "It can no longer open the files on this device. To connect again, both devices have to confirm a new code.", "Forget", close,
        ) { model.forgetDevice(d.id) }
        is Dialog.RemoveServer -> Ask("Remove “${d.server.name}”?", "It is taken out of this list, together with its saved password. Nothing is deleted on the server.", "Remove", close) { model.removeServer(d.server) }
        is Dialog.EditServer -> if (d.server?.scheme == Location.GDRIVE) GoogleDialog(model, d.server, null, close) else ServerDialog(model, d.server, d.address, close)
        is Dialog.GoogleDrive -> GoogleDialog(model, d.server, d.note, close)
        is Dialog.Connection -> ConnectionDialog(model, d.question, d.retry, close)
        Dialog.EmptyTrash -> {
            val chosen = model.pane.trashed.filter { it.entry.location in model.pane.selection }.ifEmpty { model.pane.trashed }
            Ask("Delete for good?", "${items(chosen.size)} will be deleted and can’t be brought back.", "Delete", close) {
                model.graph.jobs.start(Work.EmptyTrash(chosen))
                model.pane.selection = emptySet()
            }
        }
    }
    ConflictDialog(model)
}

@Composable
fun Ask(title: String, text: String, yes: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit = {}, action: () -> Unit) = AlertDialog(
    onDismissRequest = close, title = { Text(title) },
    text = { Column(Modifier.verticalScroll(rememberScrollState())) { if (text.isNotEmpty()) Text(text); content() } },
    confirmButton = { TextButton({ close(); action() }) { Text(yes) } },
    dismissButton = { TextButton(close) { Text("Cancel") } },
)

/** With a mouse, a dialog's field is ready for typing right away. By touch, that would only cover half the screen with a keyboard. */
@Composable
private fun Modifier.typeHere(): Modifier {
    if (!LocalPlatform.current.hasMouse) return this
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    return focusRequester(focus)
}

/** Asks for a name. For files the part before the extension starts out selected. */
@Composable
fun NameDialog(title: String, initial: String, yes: String, keepExtension: Boolean, close: () -> Unit, extra: @Composable ColumnScope.() -> Unit = {}, action: (String) -> Unit) {
    val dot = if (keepExtension) initial.lastIndexOf('.').takeIf { it > 0 } ?: initial.length else initial.length
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, dot))) }
    val focus = remember { FocusRequester() }
    val ok = Location.isSafeName(value.text.trim())
    val done = { if (ok) { close(); action(value.text.trim()) } }
    AlertDialog(
        onDismissRequest = close, title = { Text(title) },
        text = {
            Column {
                extra()
                OutlinedTextField(
                    value, { value = it }, Modifier.fillMaxWidth().focusRequester(focus), label = { Text("Name") }, singleLine = LocalPlatform.current.hasMouse,
                    isError = value.text.isNotEmpty() && !ok, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { done() }),
                )
            }
        },
        confirmButton = { TextButton(done, enabled = ok) { Text(yes) } },
        dismissButton = { TextButton(close) { Text("Cancel") } },
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

@Composable
private fun NewItemDialog(model: BrowserModel, d: Dialog.NewItem, close: () -> Unit) {
    var folder by remember { mutableStateOf(true) }
    NameDialog(if (folder) "New folder" else "New file", "", "Create", false, close, extra = {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(folder, { folder = true }, { Text("Folder") })
            FilterChip(!folder, { folder = false }, { Text("Empty file") })
        }
    }) { model.create(d.dir, it, folder) }
}

@Composable
private fun DeleteDialog(model: BrowserModel, d: Dialog.ConfirmDelete, close: () -> Unit) {
    var forGood by remember { mutableStateOf(d.forGood) }
    val what = if (d.entries.size == 1) "“${d.entries[0].name}”" else items(d.entries.size)
    val own = if (d.forGood) d.entries.map { model.graph.vfs[it.location].ownTrash }.distinct().singleOrNull() else null
    if (own != null) Ask("Move $what to $own?", "You can bring it back there for a while.", "Move to trash", close) { model.delete(d.entries, true) }
    else Ask(
        if (forGood) "Delete $what for good?" else "Move $what to the trash?",
        if (forGood) "This can’t be undone." else "You can bring it back from the trash.", if (forGood) "Delete" else "Move to trash", close,
        content = {
            if (!d.forGood) Row(Modifier.fillMaxWidth().clickable { forGood = !forGood }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(forGood, { forGood = it })
                Text("Delete for good, without the trash")
            } else Text("There is no trash here.", Modifier.padding(top = 8.dp))
        },
    ) { model.delete(d.entries, forGood) }
}

@Composable
private fun TransferDialog(model: BrowserModel, d: Dialog.ConfirmTransfer, close: () -> Unit) {
    var path by remember { mutableStateOf(d.to.path) }
    val what = if (d.sources.size == 1) "“${d.sources[0].name}”" else items(d.sources.size)
    fun go(move: Boolean) {
        close()
        // A path is meant on the same device or server, unless a whole address was pasted.
        val to = if ("://" in path) Location.parse(path) else if (path.startsWith("/")) d.to.copy(path = Location.normalize(path)) else null
        if (to == null) model.say("That is not a path this app understands.") else model.transfer(d.sources, to, move)
    }
    AlertDialog(
        onDismissRequest = close, title = { Text("Transfer $what") },
        text = {
            val root = generateSequence(d.to) { it.parent }.last()
            OutlinedTextField(path, { path = it }, Modifier.fillMaxWidth().typeHere(), label = { Text("To folder") }, singleLine = LocalPlatform.current.hasMouse, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { go(d.move) }), supportingText = if (d.to.isLocal) null else ({ Text("On ${nameOf(root, model)}") }))
        },
        confirmButton = {
            Row {
                TextButton(close) { Text("Cancel") }
                // The suggested one comes last, where the thumb is.
                TextButton({ go(!d.move) }) { Text(if (d.move) "Copy" else "Move") }
                TextButton({ go(d.move) }) { Text(if (d.move) "Move" else "Copy") }
            }
        },
    )
}

@Composable
private fun GoToDialog(model: BrowserModel, text: String, close: () -> Unit) {
    var value by remember { mutableStateOf(TextFieldValue(text, TextRange(0, text.length))) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = close, title = { Text("Go to address") },
        text = { OutlinedTextField(value, { v ->
            // A long address may fill several lines, but Enter on a keyboard still means go.
            if (v.text.count { it == '\n' } == 1 && v.text.length == value.text.length - value.selection.length + 1) { close(); model.goTo(value.text) }
            else value = if ('\n' in v.text) v.copy(v.text.replace("\n", "")) else v
        }, Modifier.fillMaxWidth().typeHere(), singleLine = LocalPlatform.current.hasMouse, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { close(); model.goTo(value.text) })) },
        confirmButton = { TextButton({ close(); model.goTo(value.text) }) { Text("Go") } },
        dismissButton = {
            TextButton({ scope.launch { clipboard.setClipEntry(model.graph.platform.clip(value.text)); close() } }) { Text("Copy") }
        },
    )
}

@Composable
private fun BatchRenameDialog(model: BrowserModel, d: Dialog.BatchRename, close: () -> Unit) {
    var plan by remember { mutableStateOf(RenamePlan()) }
    val preview = remember(plan) { plan.preview(d.entries) }
    val problem = remember(preview) { RenamePlan.problem(preview, d.others) }
    AlertDialog(
        onDismissRequest = close, title = { Text("Rename ${d.entries.size} items") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(plan.pattern, { plan = plan.copy(pattern = it) }, Modifier.fillMaxWidth(), label = { Text("New name") }, supportingText = { Text("{name} is the old name, {n} is a number") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(false, { plan = plan.copy(pattern = plan.pattern + "{name}") }, { Text("{name}") })
                    FilterChip(false, { plan = plan.copy(pattern = plan.pattern + "{n}") }, { Text("{n}") })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(plan.find, { plan = plan.copy(find = it) }, Modifier.weight(1f), label = { Text("Find") }, singleLine = true)
                    OutlinedTextField(plan.replace, { plan = plan.copy(replace = it) }, Modifier.weight(1f), label = { Text("Replace with") }, singleLine = true)
                }
                if (problem != null) Text(problem, color = MaterialTheme.colorScheme.error)
                Text("Preview", style = MaterialTheme.typography.labelLarge)
                preview.take(6).forEach { (e, n) -> Text("${e.location.name}  →  $n", style = MaterialTheme.typography.bodySmall) }
                if (preview.size > 6) Text("and ${preview.size - 6} more", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton({ close(); model.rename(preview) }, enabled = problem == null && preview.any { it.first.location.name != it.second }) { Text("Rename") } },
        dismissButton = { TextButton(close) { Text("Cancel") } },
    )
}

@Composable
private fun AppLine(app: AppChoice, click: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = click).heightIn(min = 52.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    if (app.icon != null) Image(app.icon, null, Modifier.size(36.dp)) else Icon(Icons.Default.Apps, null, Modifier.size(36.dp))
    Spacer(Modifier.width(14.dp))
    Text(app.label, style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun TerminalDialog(d: Dialog.ChooseTerminal, close: () -> Unit) = AlertDialog(
    onDismissRequest = close, title = { Text("Which terminal?") },
    text = {
        Column {
            Text("It will be used from now on. You can change it in the settings.", Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                d.apps.forEach { a -> AppLine(a) { close(); d.chosen(a) } }
            }
        }
    },
    confirmButton = {}, dismissButton = { TextButton(close) { Text("Cancel") } },
)

@Composable
private fun OpenWithDialog(model: BrowserModel, d: Dialog.OpenWith, shell: Shell, close: () -> Unit) {
    var always by remember { mutableStateOf(false) }
    val ext = d.entry.extension
    AlertDialog(
        onDismissRequest = close, title = { Text("Open “${d.entry.name}” with") },
        text = {
            Column {
                if (!d.entry.isDir && model.graph.platform.hasTextEditor) TextButton({ close(); model.openText(shell, d.entry); if (always && ext.isNotEmpty()) model.rememberBuiltIn(d.entry) }) { Text("FolderWorX text editor") }
                if (d.apps.isEmpty()) Text("No app on this device can open files.")
                else if (d.anyType) Text("No app says it can open this type. One of these may still work.", Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    d.apps.forEach { app ->
                        AppLine(app) {
                            close()
                            if (model.launch(shell, d.entry, app.id)) { if (always) model.rememberApp(d.entry, app.id) }
                            else model.say("${app.label} could not open this file.")
                        }
                    }
                }
                if (ext.isNotEmpty()) Row(Modifier.fillMaxWidth().clickable { always = !always }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(always, { always = it })
                    Text("Always for .$ext files")
                }
            }
        },
        confirmButton = { if (!d.anyType) TextButton({ model.chooseApp(d.entry, true) }) { Text("More apps") } },
        dismissButton = { TextButton(close) { Text("Cancel") } },
    )
}

@Composable
private fun <T> Choices(title: String, options: List<T>, chosen: T?, label: (T) -> String, choose: (T) -> Unit) = Column {
    Text(title, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { options.forEach { o -> FilterChip(o == chosen, { choose(o) }, { Text(label(o)) }) } }
}

@Composable
private fun ViewDialog(model: BrowserModel, close: () -> Unit) {
    val pane = model.pane
    val v = pane.view
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = close, title = { Text("Sort and view") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Choices("Sort by", SortBy.entries, v.sort.by, { it.label }) { pane.changeView(v.copy(sort = Sort(it, it == SortBy.NAME || it == SortBy.TYPE))) }
                val names = when (v.sort.by) {
                    SortBy.NAME, SortBy.TYPE -> "A to Z" to "Z to A"
                    SortBy.MODIFIED -> "Oldest first" to "Newest first"
                    SortBy.SIZE -> "Smallest first" to "Largest first"
                }
                Choices("Order", listOf(true, false), v.sort.ascending, { if (it) names.first else names.second }) { pane.changeView(v.copy(sort = v.sort.copy(ascending = it))) }
                Choices("Show as", Layout.entries, v.layout, { it.label }) { pane.changeView(v.copy(layout = it)) }
                Text("Remembered for this folder.", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(close) { Text("Done") } },
        dismissButton = { TextButton({ scope.launch { model.graph.settings.setViewEverywhere(v) }; close() }) { Text("Use everywhere") } },
    )
}

@Composable
private fun FilterDialog(pane: PaneModel, close: () -> Unit) {
    val f = pane.filter
    AlertDialog(
        onDismissRequest = close, title = { Text("Filter") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Choices("Changed", Age.entries, f.age, { it.label }) { pane.changeFilter(f.copy(age = if (f.age == it) null else it)) }
                Choices("Size", SizeRange.entries, f.size, { it.label }) { pane.changeFilter(f.copy(size = if (f.size == it) null else it)) }
            }
        },
        confirmButton = { TextButton(close) { Text("Done") } },
        dismissButton = { TextButton({ pane.changeFilter(f.copy(age = null, size = null)); close() }) { Text("Clear") } },
    )
}

@Composable
private fun PropertiesDialog(model: BrowserModel, entries: List<Entry>, close: () -> Unit) {
    data class Sum(val files: Int, val folders: Int, val bytes: Long, val done: Boolean)
    val single = entries.singleOrNull()
    val vfs = model.graph.vfs
    val sum by produceState(Sum(0, 0, 0, false), entries) {
        withContext(Dispatchers.IO) {
            var files = 0
            var folders = 0
            var bytes = 0L
            var shown = 0L
            fun add(e: Entry): Boolean {
                ensureActive()
                if (e.isDir) folders++ else { files++; bytes += e.size }
                if (System.nanoTime() - shown > 200_000_000) { shown = System.nanoTime(); value = Sum(files, folders, bytes, false) }
                return true
            }
            entries.forEach { e -> add(e); if (e.isDir && !e.isLink) vfs.walk(e.location) { add(it) } }
            value = Sum(files, folders, bytes, true)
        }
    }
    var hash by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    @Composable
    fun fact(name: String, text: String) = Column(Modifier.padding(vertical = 4.dp)) {
        Text(name, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
    AlertDialog(
        onDismissRequest = close, title = { Text(single?.name ?: items(entries.size)) },
        text = {
            SelectionContainer {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (single != null) {
                        fact("Location", single.location.parent?.let { if (it.isLocal) shownPath(it.path) else it.path } ?: "/")
                        fact("Type", if (single.isDir) "Folder" else Mime.of(single.location.name))
                        fact("Changed", formatFullDate(single.modified))
                        if (single.isLink) fact("Link", "This is a link to another place.")
                    }
                    fact("Size", if (sum.bytes >= 1000) "${formatSize(sum.bytes)} (%,d bytes)".format(sum.bytes) else "${sum.bytes} bytes")
                    if (entries.any { it.isDir }) fact("Contains", "${sum.files} files, ${(sum.folders - entries.count { it.isDir })} folders" + if (sum.done) "" else " so far…")
                    if (single != null && !single.isDir) {
                        if (hash != null) fact("SHA-256", hash!!)
                        else TextButton({
                            hash = "Calculating…"
                            scope.launch {
                                hash = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val md = MessageDigest.getInstance("SHA-256")
                                        vfs[single.location].input(single.location).use { s ->
                                            val b = ByteArray(1 shl 18)
                                            while (true) { ensureActive(); val n = s.read(b); if (n < 0) break; md.update(b, 0, n) }
                                        }
                                        md.digest().joinToString("") { "%02x".format(it) }
                                    }.getOrElse { it.message ?: "Could not be read" }
                                }
                            }
                        }) { Text("Calculate SHA-256") }
                    }
                }
            }
        },
        confirmButton = { TextButton(close) { Text("Close") } },
    )
}

@Composable
private fun ConflictDialog(model: BrowserModel) {
    val q = model.graph.jobs.question.collectAsStateWithLifecycle().value ?: return
    var forAll by remember(q) { mutableStateOf(false) }
    var choice by remember(q) { mutableStateOf(Resolution.KEEP_BOTH) }
    AlertDialog(
        onDismissRequest = { },
        title = { Text("“${q.existing.name}” already exists") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("New: ${formatSize(q.source.size)}, ${formatFullDate(q.source.modified)}", style = MaterialTheme.typography.bodyMedium)
                Text("Already there: ${formatSize(q.existing.size)}, ${formatFullDate(q.existing.modified)}", style = MaterialTheme.typography.bodyMedium)
                Resolution.entries.forEach { r ->
                    Row(Modifier.fillMaxWidth().clickable { choice = r }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(choice == r, { choice = r })
                        Text(r.label)
                    }
                }
                if (q.several) Row(Modifier.fillMaxWidth().clickable { forAll = !forAll }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(forAll, { forAll = it })
                    Text("Do this for all")
                }
            }
        },
        confirmButton = { TextButton({ q.reply(Decision(choice, forAll)) }) { Text("Continue") } },
        dismissButton = { TextButton({ q.reply(null) }) { Text("Stop") } },
    )
}

@Composable
private fun OperationsDialog(model: BrowserModel, close: () -> Unit) {
    val jobs by model.graph.jobs.jobs.collectAsStateWithLifecycle()
    val runner = model.graph.jobs
    if (jobs.isEmpty()) {
        LaunchedEffect(Unit) { close() }
        return
    }
    AlertDialog(
        onDismissRequest = close, title = { Text("File operations") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                jobs.forEach { j ->
                    Column {
                        Text(j.title, style = MaterialTheme.typography.titleSmall)
                        if (j.active) {
                            val p = j.progress
                            LinearProgressIndicator({ p.fraction / 1000f }, Modifier.fillMaxWidth().padding(vertical = 6.dp))
                            Text(
                                listOfNotNull(
                                    if (p.totalBytes > 0) "${formatSize(p.bytes)} of ${formatSize(p.totalBytes)}" else null,
                                    if (p.totalFiles > 1) "${p.files} of ${p.totalFiles}" else null,
                                    if (j.state == JobState.RUNNING && j.bytesPerSecond > 0) "${formatSize(j.bytesPerSecond)}/s" else null,
                                ).joinToString("  ·  "), style = MaterialTheme.typography.bodySmall,
                            )
                            if (p.current.isNotEmpty()) Text(p.current, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                            j.pauseReason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                            Row {
                                if (j.state == JobState.PAUSED) TextButton({ runner.resume(j.id) }) { Text("Resume") } else TextButton({ runner.pause(j.id) }) { Text("Pause") }
                                TextButton({ runner.cancel(j.id) }) { Text("Cancel") }
                            }
                        } else {
                            j.failures.take(20).forEach { Text(if (it.location.isRoot) it.reason else "${it.location.name}: ${it.reason}", style = MaterialTheme.typography.bodySmall) }
                            if (j.failures.size > 20) Text("and ${j.failures.size - 20} more", style = MaterialTheme.typography.bodySmall)
                            if (j.work is Work.Copy || j.work is Work.Move) TextButton({ runner.retry(j) }) { Text("Try these again") }
                            if ((j.work as? Work.Custom)?.again == true) TextButton({ runner.retry(j) }) { Text("Try again") }
                        }
                        HorizontalDivider(Modifier.padding(top = 8.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton({ runner.clearFinished(); close() }) { Text("Close") } },
    )
}
