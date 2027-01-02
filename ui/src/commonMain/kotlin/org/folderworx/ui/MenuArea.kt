package org.folderworx.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import kotlinx.coroutines.launch
import org.folderworx.data.Prefs
import org.folderworx.net.Typed
import org.folderworx.vfs.Location

fun terminalLabel(l: Location) = if (l.isLocal) "Open in terminal" else "Open in terminal (SSH)"

/** Collects what a menu offers. */
class MenuItems(val model: BrowserModel, val copy: (String) -> Unit) {
    class Item(val text: String, val enabled: Boolean, val action: () -> Unit)
    /** Null is a line between groups. */
    val all = ArrayList<Item?>()
    fun entry(text: String, enabled: Boolean = true, action: () -> Unit) { all += Item(text, enabled, action) }
    fun line() { if (all.lastOrNull() != null) all += null }

    fun copyAddress(l: Location) = entry("Copy address") { copy(Typed.show(l, model.graph.servers.servers.value)) }
    fun elsewhere(p: Place) {
        entry("Open in a new tab") { model.openTab(p) }
        if (p is Place.Folder) entry("Open side by side") { model.openBeside(p) }
    }
    fun terminal(l: Location) { if (model.hasTerminal(l)) entry(terminalLabel(l)) { model.openTerminal(l) } }
    /** What can be done with any folder, wherever it is shown. */
    fun folder(l: Location, prefs: Prefs, open: () -> Unit = { model.pane.go(Place.Folder(l)) }) {
        entry("Open", action = open)
        elsewhere(Place.Folder(l))
        terminal(l)
        line()
        copyAddress(l)
        entry(if (l in prefs.favorites) "Remove from favorites" else "Add to favorites") { model.toggleFavorite(l) }
        entry("Properties") { model.pane.properties(model, l) }
    }
}

/** Something with a menu of its own under the right mouse button. Without a mouse it is only the thing itself. */
@Composable
fun MenuArea(model: BrowserModel, items: MenuItems.() -> Unit, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    if (!model.graph.platform.hasMouse) return Box(modifier, content = content)
    var at by remember { mutableStateOf<Offset?>(null) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Box(modifier.pointerInput(Unit) {
        awaitEachGesture {
            // Before what is inside sees it, which would take it for a click.
            val down = awaitPress(PointerEventPass.Initial)
            if (currentEvent.buttons.isSecondaryPressed) { down.consume(); at = down.position }
        }
    }) {
        content()
        Box(Modifier.offset { at?.round() ?: IntOffset.Zero }) {
            val close = { at = null }
            DropdownMenu(at != null, close) {
                MenuIsOpen(model, close)
                MenuItems(model) { t -> scope.launch { clipboard.setClipEntry(model.graph.platform.clip(t)) } }.apply(items).all.forEach { i ->
                    if (i == null) HorizontalDivider() else DropdownMenuItem({ Text(i.text) }, { close(); i.action() }, Modifier.height(34.dp), enabled = i.enabled)
                }
            }
        }
    }
}

/** For menus that are drawn elsewhere. What lies inside comes first. The place is one in the window. */
@Composable
fun Modifier.onRightClick(menu: (Offset) -> Unit): Modifier {
    var root by remember { mutableStateOf(Offset.Zero) }
    val now by rememberUpdatedState(menu)
    return onGloballyPositioned { root = it.positionInRoot() }.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitPress()
            if (currentEvent.buttons.isSecondaryPressed && !down.isConsumed) { down.consume(); now(root + down.position) }
        }
    }
}
