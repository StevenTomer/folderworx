package org.folderworx.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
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
        }) { BrowserScreen(model, p, shell) }
    }
}
