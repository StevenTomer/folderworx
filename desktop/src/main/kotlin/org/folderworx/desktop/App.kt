package org.folderworx.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.folderworx.ops.Settle
import org.folderworx.ui.BrowserModel
import org.folderworx.ui.BrowserScreen
import org.folderworx.ui.FolderWorXTheme
import org.folderworx.ui.Mode
import org.folderworx.ui.Shell
import org.folderworx.vfs.Location

/** What is in the window. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun App(graph: DesktopGraph, model: BrowserModel, shell: Shell, start: Location? = null) {
    // Nothing is drawn until the settings are read, which takes a few milliseconds.
    val prefs by graph.prefs.collectAsState()
    val p = prefs ?: return
    remember { model.begin(Mode.Browse, start); true }
    CompositionLocalProvider(LocalUriHandler provides Web) { FolderWorXTheme(graph.platform, p) {
        // The menu of text fields is the toolkit's own, and white if nobody says otherwise.
        val look = androidx.compose.material3.MaterialTheme.colorScheme
        CompositionLocalProvider(androidx.compose.foundation.LocalContextMenuRepresentation provides androidx.compose.foundation.DefaultContextMenuRepresentation(look.surfaceContainer, look.onSurface, look.surfaceContainerHighest)) {
        Box(Modifier.fillMaxSize().pointerInput(Unit) {
            // The extra buttons on the side of many mice.
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    if (e.type == PointerEventType.Press) when (e.button) {
                        PointerButton.Back -> if (!model.covered) model.pane.back() else BackStack.back()
                        PointerButton.Forward -> if (!model.covered) model.pane.forward()
                        else -> Unit
                    }
                }
            }
        }) {
            BrowserScreen(model, p, shell)
            val leaving by graph.leaveQuestion.collectAsState()
            leaving?.let { LeaveDialog(graph, it) }
            val saving by graph.saveQuestion.collectAsState()
            saving?.let { SaveDialog(it) }
        }
        }
    } }
}

/** Opens pages in the person's own browser. Java's way to do that only works on some desktops. */
private object Web : UriHandler {
    override fun openUri(uri: String) {
        require(listOf(listOf("xdg-open"), listOf("gio", "open")).any { c -> DesktopApp.find(c[0]) != null && XdgApps.run(c + uri) }) { "no browser" }
    }
}

@Composable
private fun SaveDialog(q: DesktopGraph.SaveQuestion) = AlertDialog(
    onDismissRequest = {}, title = { Text(if (q.clash.gone) "“${q.clash.name}” is gone from the server" else "“${q.clash.name}” has changed on the server") },
    text = { Text(if (q.clash.gone) "It was deleted, moved or renamed while you were working on it. You can save your version there again." else "Somebody else has changed it since you opened it. If you replace it, their changes are lost.") },
    confirmButton = {
        if (q.clash.gone) TextButton({ q.answer.complete(Settle.REPLACE) }) { Text("Save again") }
        else TextButton({ q.answer.complete(Settle.KEEP_BOTH) }) { Text("Keep both") }
    },
    dismissButton = {
        Row {
            TextButton({ q.answer.complete(Settle.LATER) }) { Text("Not now") }
            if (!q.clash.gone) TextButton({ q.answer.complete(Settle.REPLACE) }) { Text("Replace") }
        }
    },
)

@Composable
private fun LeaveDialog(graph: DesktopGraph, q: DesktopGraph.LeaveQuestion) {
    var always by remember(q) { mutableStateOf(false) }
    fun answer(yes: Boolean) {
        if (always) graph.scope.launch { graph.settings.setLeavesWifi(yes) }
        q.answer.complete(yes)
    }
    AlertDialog(
        onDismissRequest = { answer(false) }, title = { Text("Copy faster with “${q.device}”?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("The two devices are not on the same network. They can open a private one, which is many times faster than Bluetooth.")
                Text("This PC then leaves “${q.network}” and is not on the internet through it. It goes back by itself when the devices are done.")
                Row(Modifier.fillMaxWidth().toggleable(always, role = Role.Checkbox) { always = it }.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(always, null)
                    Text("Don’t ask again", Modifier.padding(start = 12.dp))
                }
            }
        },
        confirmButton = { TextButton({ answer(true) }) { Text("Use private Wi-Fi") } },
        dismissButton = { TextButton({ answer(false) }) { Text("Stay on Bluetooth") } },
    )
}
