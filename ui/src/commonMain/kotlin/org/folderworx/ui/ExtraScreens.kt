package org.folderworx.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.folderworx.compare.Action
import org.folderworx.compare.Compare
import org.folderworx.compare.Compared
import org.folderworx.compare.Difference
import org.folderworx.compare.SyncPlan
import org.folderworx.data.Prefs
import org.folderworx.ops.Control
import org.folderworx.ops.Progress
import org.folderworx.usage.Usage
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location
import java.io.IOException

fun BrowserModel.pinShortcut(l: Location) {
    if (!graph.platform.pin(l, nameOf(l, this))) say("This home screen does not allow shortcuts.")
}

@Composable
private fun Head(title: String, back: () -> Unit) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
    Text(title, style = MaterialTheme.typography.titleLarge)
}

private fun count(files: Number) = if (files.toLong() == 1L) "1 file" else "%,d files".format(files.toLong())

@Composable
fun UsageScreen(model: BrowserModel, shell: Shell, root: Location, close: () -> Unit) {
    var usage by remember(root) { mutableStateOf<Usage?>(null) }
    var error by remember(root) { mutableStateOf<String?>(null) }
    var at by remember(root) { mutableStateOf(root) }
    var files by remember(root) { mutableStateOf(false) }
    var counted by remember(root) { mutableStateOf("") }
    val back = { if (at == root || files) close() else at = at.parent!! }
    BackHandler { back() }
    LaunchedEffect(root) {
        val u = Usage(model.graph.vfs, root)
        val watch = launch { while (true) { delay(300); counted = "${count(u.files)}, ${formatSize(u.bytes)} so far" } }
        try {
            withContext(Dispatchers.IO) { val job = coroutineContext[Job]!!; u.scan { job.ensureActive() } }
            usage = u
        } catch (e: IOException) {
            error = e.message
        } finally {
            watch.cancel()
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Head(if (files) "Largest files" else nameOf(at, model), back)
        val u = usage
        if (u == null) {
            if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(error ?: "Adding up… $counted", Modifier.padding(20.dp))
            return@Column
        }
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(!files, { files = false }, { Text("Folders") })
            FilterChip(files, { files = true }, { Text("Largest files") })
        }
        val here = u.of(at)
        if (!files) Text("${formatSize(here.bytes)} in ${count(here.files)}", Modifier.padding(horizontal = 20.dp, vertical = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (u.unreadable > 0) Text("${if (u.unreadable == 1) "One folder" else "${u.unreadable} folders"} can’t be read. ${model.graph.platform.unreadable}", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall)

        @Composable
        fun bar(e: Entry, bytes: Long, most: Long, note: String, click: () -> Unit) = MenuArea(model, {
            if (e.isDir) { entry("Look inside", action = click); entry("Open this folder") { close(); model.pane.go(Place.Folder(e.location)) } } else entry("Open") { close(); model.showInFolder(e); model.open(shell, e) }
            entry("Show in folder") { close(); model.showInFolder(e) }
            line()
            copyAddress(e.location)
        }) { Row(
            Modifier.fillMaxWidth().clickable(onClick = click).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            FileIcon(e, 32.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row {
                    Text(e.name, Modifier.weight(1f))
                    Text(formatSize(bytes), Modifier.padding(start = 12.dp), style = MaterialTheme.typography.labelLarge)
                }
                Box(Modifier.padding(vertical = 4.dp).fillMaxWidth().height(6.dp).background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(3.dp))) {
                    Box(Modifier.fillMaxWidth(if (most > 0) (bytes.toFloat() / most).coerceIn(0f, 1f) else 0f).height(6.dp).background(MaterialTheme.colorScheme.primary, RoundedCornerShape(3.dp)))
                }
                if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } }
        fun show(e: Entry) { close(); model.showInFolder(e) }
        if (files) {
            val largest = remember(u) { u.largest() }
            LazyColumn(Modifier.weight(1f)) {
                items(largest) { e -> bar(e, e.size, largest.first().size, e.location.parent!!.path.removePrefix(root.path).ifEmpty { "/" }) { show(e) } }
            }
        } else {
            val inside = remember(u, at) { u.inside(at) }
            val small = remember(u, at) { u.smallFiles(at) }
            LazyColumn(Modifier.weight(1f)) {
                items(inside) { w -> bar(w.entry, w.bytes, here.bytes, if (w.entry.isDir) count(w.files) else "") { if (w.entry.isDir) at = w.entry.location else show(w.entry) } }
                if (small > 0) item { Text("Small files: ${formatSize(small)}", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (at != root) TextButton({ close(); model.pane.go(Place.Folder(at)) }, Modifier.padding(8.dp)) { Text("Open this folder") }
        }
    }
}

@Composable
fun CompareOptionsDialog(model: BrowserModel, close: () -> Unit) {
    val left = model.tabs[model.tab].folder ?: return close()
    val right = model.second?.folder ?: return close()
    var content by remember { mutableStateOf(false) }
    Ask(
        "Compare two folders", "First: ${where(left, model)}\nSecond: ${where(right, model)}", "Compare", close,
        content = {
            Row(Modifier.fillMaxWidth().clickable { content = !content }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(content, { content = it })
                Text("Also read and compare the contents. This takes much longer.")
            }
            Text("Files are compared by size and date, or only by size where the dates aren’t reliable, as on most FTP and WebDAV servers.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
            Text("Nothing is changed yet.", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
        },
    ) {
        if (left.contains(right) || right.contains(left)) model.say("One of these folders is inside the other.")
        else model.comparing = CompareJob(left, right, content)
    }
}

private fun where(l: Location, model: BrowserModel) = shownTrail(l, model).joinToString(" › ") { nameOf(it, model) }

@Composable
fun CompareScreen(model: BrowserModel, prefs: Prefs, job: CompareJob, close: () -> Unit) {
    var result by remember(job) { mutableStateOf<Compared?>(null) }
    var error by remember(job) { mutableStateOf<String?>(null) }
    var progress by remember(job) { mutableStateOf(Progress()) }
    var toRight by remember { mutableStateOf(true) }
    var extras by remember { mutableStateOf(false) }
    var newer by remember { mutableStateOf(false) }
    var sure by remember { mutableStateOf(false) }
    var round by remember { mutableIntStateOf(0) }
    BackHandler { close() }
    LaunchedEffect(job, round) {
        result = null
        try {
            result = withContext(Dispatchers.IO) {
                val me = coroutineContext[Job]!!
                var last = 0L
                Compare(model.graph.vfs, object : Control {
                    override fun checkpoint() = me.ensureActive()
                    override fun progress(p: Progress) { val now = System.nanoTime(); if (now - last > 200_000_000) { last = now; progress = p } }
                }).run(job.left, job.right, job.byContent, prefs.showHidden)
            }
        } catch (e: IOException) {
            error = e.message
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Head("Compare and sync", close)
        Text("First: ${where(job.left, model)}", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodyMedium)
        Text("Second: ${where(job.right, model)}", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodyMedium)
        val c = result
        if (c == null) {
            if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
            Text(error ?: "Comparing… ${progress.current}", Modifier.padding(20.dp))
            return@Column
        }
        val plan = remember(c, toRight, extras, newer) { SyncPlan.make(c, job.left, job.right, toRight, extras, newer) }
        val shown = remember(c) { c.pairs.filter { it.difference != Difference.SAME } }
        val same = c.pairs.size - shown.size
        Text(if (shown.isEmpty()) "The folders are the same: ${items(same)}." else "${items(shown.size)} differ, ${items(same)} the same.", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
        if (c.failures.isNotEmpty()) Text("${items(c.failures.size)} could not be read and are left alone.", Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.error)
        val actions = remember(plan) { plan.steps.associate { it.path to it.action } }
        LazyColumn(Modifier.weight(1f)) {
            items(shown, key = { it.path }) { p ->
                MenuArea(model, {
                    fun show(text: String, e: Entry?, second: Boolean) = entry(text, e != null) { close(); model.secondActive = second && model.second != null; model.showInFolder(e!!) }
                    show("Show in the first folder", p.left, false)
                    show("Show in the second folder", p.right, true)
                    line()
                    copyAddress((p.left ?: p.right!!).location)
                }) { Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    FileIcon(p.left ?: p.right!!, 28.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.path)
                        Text(p.difference.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val a = actions[p.path]
                    Text(a?.label ?: "Leave", style = MaterialTheme.typography.labelLarge, color = when (a) { Action.REMOVE -> MaterialTheme.colorScheme.error; null -> MaterialTheme.colorScheme.onSurfaceVariant; else -> MaterialTheme.colorScheme.primary })
                } }
            }
        }
        if (shown.isNotEmpty()) {
            HorizontalDivider()
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(toRight, { toRight = true }, { Text("Update the second") })
                    FilterChip(!toRight, { toRight = false }, { Text("Update the first") })
                }
                Row(Modifier.fillMaxWidth().clickable { newer = !newer }, verticalAlignment = Alignment.CenterVertically) { Checkbox(newer, { newer = it }); Text("Replace files even if they are newer") }
                Row(Modifier.fillMaxWidth().clickable { extras = !extras }, verticalAlignment = Alignment.CenterVertically) { Checkbox(extras, { extras = it }); Text("Delete what the other side does not have") }
                val writable = model.graph.vfs[plan.to].writable
                Button({ sure = true }, Modifier.fillMaxWidth(), enabled = plan.steps.isNotEmpty() && writable) { Text(if (!writable) "This side can’t be changed" else if (plan.steps.isEmpty()) "Nothing to do" else "Sync ${items(plan.steps.size)}") }
            }
        }
        if (sure) {
            fun n(a: Action) = plan.steps.count { it.action == a }
            val trash = model.graph.trash.covers(plan.to.child("x"))
            AlertDialog(
                onDismissRequest = { sure = false }, title = { Text("Update “${nameOf(plan.to, model)}”?") },
                text = {
                    Column {
                        Text("${n(Action.ADD)} new, ${n(Action.REPLACE)} replaced, ${n(Action.REMOVE)} deleted. The other folder is not changed.")
                        if (n(Action.REPLACE) > 0) Text("Replaced files can’t be brought back.", Modifier.padding(top = 8.dp))
                        if (n(Action.REMOVE) > 0) Text(if (trash) "Deleted items go to the trash." else model.graph.vfs[plan.to].ownTrash?.let { "Deleted items go to $it." } ?: "There is no trash here. Deleted items are gone for good.", Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error)
                    }
                },
                confirmButton = { TextButton({ sure = false; close(); model.sync(plan) }) { Text("Sync") } },
                dismissButton = { TextButton({ sure = false }) { Text("Cancel") } },
            )
        }
    }
}
