package org.folderworx.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import kotlinx.coroutines.launch
import org.folderworx.archive.ArchiveFileSystem
import org.folderworx.data.Prefs
import org.folderworx.net.Typed
import org.folderworx.vfs.FileKind
import org.folderworx.vfs.Location

/** As long as a menu is there, keys are not for what lies behind it. */
@Composable
fun MenuIsOpen(model: BrowserModel, close: () -> Unit) = DisposableEffect(model) {
    model.closeMenu = close
    onDispose { model.closeMenu = null }
}

/** What the right mouse button shows, for the selected files or for the folder itself. [at] is a place in the window. */
@Composable
fun ContextMenu(model: BrowserModel, pane: PaneModel, shell: Shell, prefs: Prefs, at: Offset?, close: () -> Unit) {
    var root by remember { mutableStateOf(Offset.Zero) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    fun copy(l: Location) { scope.launch { clipboard.setClipEntry(model.graph.platform.clip(Typed.show(l, model.graph.servers.servers.value))) } }
    Box(Modifier.onGloballyPositioned { root = it.positionInRoot() }) {
        Box(Modifier.offset { if (at == null) IntOffset.Zero else (at - root).round() }) {
            DropdownMenu(at != null, close) {
                MenuIsOpen(model, close)
                @Composable
                fun entry(text: String, enabled: Boolean = true, action: () -> Unit) = DropdownMenuItem({ Text(text) }, { close(); action() }, Modifier.height(34.dp), enabled = enabled)
                val s = pane.selected
                val folder = pane.folder
                val writable = folder != null && model.graph.vfs[folder].writable
                if (pane.place == Place.Bin) {
                    val chosen = pane.trashed.filter { it.entry.location in pane.selection }
                    entry("Restore", chosen.isNotEmpty()) { model.graph.jobs.start(org.folderworx.ops.Work.Restore(chosen)); pane.selection = emptySet() }
                    entry(if (chosen.isEmpty()) "Empty trash…" else "Delete for good…", pane.trashed.isNotEmpty()) { model.dialog = Dialog.EmptyTrash }
                    HorizontalDivider()
                    entry("Select all", pane.trashed.isNotEmpty()) { pane.selection = pane.trashed.mapTo(HashSet()) { it.entry.location } }
                    entry("Refresh") { pane.pull() }
                } else if (s.isEmpty()) {
                    entry("New folder or file…", writable) { model.dialog = Dialog.NewItem(folder!!) }
                    entry("Paste", writable && model.clipboard != null) { model.paste() }
                    entry("Select all", pane.visible().isNotEmpty()) { pane.selectAll() }
                    HorizontalDivider()
                    entry("Sort and view…", folder != null) { model.dialog = Dialog.ViewOptions }
                    entry("Refresh") { pane.pull() }
                    if (folder != null) {
                        entry(if (folder in prefs.favorites) "Remove from favorites" else "Add to favorites") { model.toggleFavorite(folder) }
                        if (folder.isLocal && model.hasTerminal) entry("Open in terminal") { model.openTerminal(folder) }
                        entry("Copy address") { copy(folder) }
                        entry("Folder properties") { pane.properties(model, folder) }
                    }
                } else {
                    val one = s.singleOrNull()
                    val files = s.none { it.isDir }
                    val change = s.all { model.graph.vfs[it.location].writable }
                    if (one != null) entry("Open") { model.open(shell, one) }
                    if (one != null && one.isDir) entry("Open in a new tab") { model.openTab(Place.Folder(one.location)) }
                    if (one != null && one.isDir) entry("Open side by side") { model.openBeside(Place.Folder(one.location)) }
                    if (one != null && one.isDir && one.location.isLocal && model.hasTerminal) entry("Open in terminal") { model.openTerminal(one.location) }
                    if (one != null && files) entry("Open with…") { model.chooseApp(one) }
                    if (one != null && (pane.showsHits || pane.place == Place.Home)) entry("Show in folder") { model.showInFolder(one) }
                    if (one != null && files && FileKind.isBrowsableArchive(one.location.name)) entry("Extract") { model.extractHere(one.location) }
                    if (one != null) HorizontalDivider()
                    entry("Cut", change) { model.clip(true) }
                    entry("Copy") { model.clip(false) }
                    if (one != null && one.isDir) entry("Paste into this folder", model.clipboard != null && change) { model.paste(one.location) }
                    HorizontalDivider()
                    entry("Rename…", change) { model.askRename() }
                    entry("Delete", change) { model.askDelete(s) }
                    val dir = folder ?: one?.location?.parent
                    entry("Compress to ZIP…", dir != null && model.graph.vfs[dir].writable) { model.dialog = Dialog.NewZip(s, dir!!) }
                    if (folder?.scheme == Location.ARCHIVE) entry("Extract everything") { model.extractHere(ArchiveFileSystem.container(folder)) }
                    HorizontalDivider()
                    if (one != null) entry(if (one.location in prefs.favorites) "Remove from favorites" else "Add to favorites") { model.toggleFavorite(one.location) }
                    if (one != null) entry("Copy address") { copy(one.location) }
                    entry("Properties") { model.dialog = Dialog.Properties(s) }
                }
            }
        }
    }
}
