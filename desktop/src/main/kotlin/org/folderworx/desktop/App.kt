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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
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
    FolderWorXTheme(graph.platform, p) {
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
        }
    }
}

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
