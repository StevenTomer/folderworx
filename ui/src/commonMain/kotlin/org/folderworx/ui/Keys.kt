package org.folderworx.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import kotlinx.coroutines.launch
import org.folderworx.vfs.Location

/** The usual keys of a PC. Everything here can be done without them, too. True if the key was for us. */
fun BrowserModel.pressed(k: KeyEvent, shell: Shell): Boolean {
    if (k.type != KeyEventType.KeyDown || tabs.isEmpty() || covered) return false
    val p = pane
    // All other keys belong to the address while it is typed.
    if (inAddress && !(k.isCtrlPressed && k.key == Key.L)) return (k.key == Key.Escape).also { if (it) panes().forEach { a -> a.address = null } }
    if (k.isCtrlPressed && !k.isAltPressed) {
        // In a text field these belong to the text.
        if (typing && k.key in setOf(Key.C, Key.X, Key.V, Key.A)) return false
        when (k.key) {
            Key.C -> clip(false)
            Key.X -> clip(true)
            Key.V -> paste()
            Key.A -> p.selectAll()
            Key.F -> searchAsked++
            Key.L -> askAddress()
            Key.T -> addTab()
            Key.W -> if (tabs.size > 1) closeTab(tab) else return false
            Key.Tab -> showTab((tab + if (k.isShiftPressed) tabs.size - 1 else 1) % tabs.size)
            Key.N -> if (k.isShiftPressed) p.folder?.let { dialog = Dialog.NewItem(it) } else return false
            Key.H -> graph.scope.launch { graph.settings.setShowHidden(graph.prefs.value?.showHidden != true) }
            else -> return false
        }
        return true
    }
    if (k.isAltPressed) {
        when (k.key) {
            Key.DirectionLeft -> p.back()
            Key.DirectionRight -> p.forward()
            Key.DirectionUp -> p.up()
            Key.Enter -> if (p.selected.isNotEmpty()) dialog = Dialog.Properties(p.selected)
            else -> return false
        }
        return true
    }
    when (k.key) {
        Key.F5 -> p.pull()
        Key.F2 -> if (p.selection.isNotEmpty()) askRename()
        Key.F4 -> p.folder?.takeIf { it.isLocal && hasTerminal }?.let(::openTerminal) ?: return false
        Key.F3 -> toggleTwoPanes()
        Key.Escape -> if (p.selection.isNotEmpty() || p.showsHits || typing) p.back() else return false
        Key.Delete -> if (typing) return false else askDelete(p.selected)
        Key.Tab -> if (second != null && !typing) secondActive = !secondActive else return false
        Key.Backspace -> if (typing) return false else p.back()
        Key.Enter, Key.NumPadEnter -> p.selected.singleOrNull()?.let { open(shell, it) } ?: return false
        Key.DirectionDown -> p.step(p.columns, k.isShiftPressed)
        Key.DirectionUp -> p.step(-p.columns, k.isShiftPressed)
        Key.DirectionRight -> if (typing || p.columns == 1) return false else p.step(1, k.isShiftPressed)
        Key.DirectionLeft -> if (typing || p.columns == 1) return false else p.step(-1, k.isShiftPressed)
        Key.PageDown -> p.step(p.page, k.isShiftPressed)
        Key.PageUp -> p.step(-p.page, k.isShiftPressed)
        Key.MoveHome -> if (typing) return false else p.step(-1_000_000, k.isShiftPressed)
        Key.MoveEnd -> if (typing) return false else p.step(1_000_000, k.isShiftPressed)
        else -> return false
    }
    return true
}

private val PaneModel.page get() = ((grid?.layoutInfo?.visibleItemsInfo?.size ?: 10) - columns).coerceAtLeast(1)
private val PaneModel.columns get() = grid?.layoutInfo?.visibleItemsInfo?.groupBy { it.offset.y }?.maxOfOrNull { it.value.size } ?: 1

/** Moves the selection along the list, or with Shift, stretches it. */
private fun PaneModel.step(by: Int, stretch: Boolean) {
    val list = visible().map { it.location }
    if (list.isEmpty()) return
    val from = list.indexOf(cursor)
    val to = if (from < 0) 0 else (from + by).coerceIn(0, list.lastIndex)
    pick(list[to], stretch)
    val g = grid ?: return
    // Titles and the header are items of the list as well, so look for the row by its key.
    val seen = g.layoutInfo.visibleItemsInfo.find { it.key == list[to].toString() }
    val view = g.layoutInfo
    if (seen == null || seen.offset.y < 0 || seen.offset.y + seen.size.height > view.viewportEndOffset) run {
        val target = if (by > 0) (to - page + 1).coerceAtLeast(0) else to
        reveal(target)
    }
}

/** Selects one file, or with [stretch], everything between it and the one chosen before. */
fun PaneModel.pick(l: Location, stretch: Boolean) {
    val list = visible().map { it.location }
    val a = list.indexOf(anchor ?: l)
    val b = list.indexOf(l)
    cursor = l
    if (!stretch || a < 0 || b < 0) { anchor = l; selection = setOf(l) }
    else selection = list.subList(minOf(a, b), maxOf(a, b) + 1).toSet()
}
