package org.folderworx.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PieChart
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.folderworx.data.Prefs
import org.folderworx.data.Volume
import org.folderworx.net.Typed
import org.folderworx.vfs.Location

/** Favorites can be files, too. */
private fun MenuItems.favorite(f: Location, prefs: Prefs, open: () -> Unit) = if (!isFileName(f)) folder(f, prefs, open) else {
    entry("Open", action = open)
    f.parent?.let { entry("Show in folder") { model.goTo(Typed.show(f, model.graph.servers.servers.value)) } }
    line()
    copyAddress(f)
    entry("Remove from favorites") { model.toggleFavorite(f) }
    entry("Properties") { model.pane.properties(model, f) }
}

@Composable
fun rememberVolumes(model: BrowserModel): List<Volume> {
    var volumes by remember { mutableStateOf(model.graph.volumes.list()) }
    LifecycleResumeEffect(Unit) { volumes = model.graph.volumes.list(); onPauseOrDispose { } }
    return volumes
}

private fun iconFor(l: Location): ImageVector = if (isFileName(l)) Icons.AutoMirrored.Filled.InsertDriveFile else when (l.name) {
    "Download" -> Icons.Default.Download
    "DCIM" -> Icons.Default.PhotoCamera
    "Pictures" -> Icons.Default.Image
    "Music" -> Icons.Default.MusicNote
    else -> Icons.Default.Folder
}

private fun isFileName(l: Location) = l.scheme != Location.ARCHIVE && org.folderworx.vfs.FileKind.of(l.name).let { it != org.folderworx.vfs.FileKind.OTHER && it != org.folderworx.vfs.FileKind.FOLDER }

@Composable
fun Sidebar(model: BrowserModel, prefs: Prefs, shell: Shell, drop: (DragAndDropEvent, Location) -> Boolean, onSettings: () -> Unit, close: () -> Unit) {
    val here = model.pane.place
    fun go(p: Place) { model.pane.go(p); close() }

    @Composable
    fun line(icon: ImageVector, text: String, place: Place?, note: String? = null, current: Boolean = false, menu: (MenuItems.() -> Unit)? = null, action: () -> Unit = { go(place!!) }) {
        if (menu != null) return MenuArea(model, menu) { line(icon, text, place, note, current, null, action) }
        val target = (place as? Place.Folder)?.location
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(10.dp))
                .background(if (current || place != null && place == here) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                .then(if (target != null) Modifier.dropTarget(target, drop) else Modifier)
                .clickable(onClick = action).heightIn(min = if (!model.graph.platform.hasMouse) 48.dp else if (note == null) 40.dp else 46.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(14.dp))
            Column {
                Text(text, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    @Composable
    fun head(text: String) = Text(text, Modifier.padding(start = 20.dp, top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

    Column(Modifier.systemBarsPadding().verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
        line(Icons.Default.History, "Recent files", Place.Home, menu = { entry("Open") { go(Place.Home) }; elsewhere(Place.Home) })
        head("Favorites")
        if (prefs.favorites.isEmpty()) Text("${model.graph.platform.tap.replaceFirstChar { it.uppercase() }} the star next to a folder’s name to keep it here.", Modifier.padding(horizontal = 20.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        prefs.favorites.forEach { f ->
            val open = { close(); model.openFavorite(shell, f) }
            line(iconFor(f), nameOf(f, model), Place.Folder(f), menu = { favorite(f, prefs, open) }, action = open)
        }
        head(model.graph.platform.deviceTitle)
        rememberVolumes(model).forEach { v ->
            line(if (v.removable) Icons.Default.SdCard else model.graph.platform.deviceIcon, v.name, Place.Folder(v.location), "${formatSize(v.free)} free", menu = { folder(v.location, prefs); entry("Storage used") { close(); model.usageAt = v.location } })
        }
        model.graph.platform.drives().forEach { d ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { line(Icons.Default.Usb, nameOf(d, model), Place.Folder(d), menu = { folder(d, prefs); line(); entry("Forget this drive") { model.removeDrive(d) } }) }
                IconButton({ model.removeDrive(d) }) { Icon(Icons.Default.Close, "Forget this drive", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        val pick = model.graph.platform.drivePicker { l -> if (l == null) model.say("Only drives connected to this device can be added here.") else model.pane.go(Place.Folder(l)) }
        if (pick != null) line(Icons.Default.Usb, "Add a USB drive", null) { close(); pick() }
        line(Icons.Default.PieChart, "Storage used", null) { close(); model.usageAt = model.graph.volumes.volumeOf(model.pane.folder ?: model.graph.volumes.internal)?.location ?: model.graph.volumes.internal }
        line(Icons.Default.Delete, "Trash", Place.Bin, menu = { entry("Open") { go(Place.Bin) }; elsewhere(Place.Bin); line(); entry("Empty trash…") { close(); model.askEmptyTrash() } })
        val links = model.graph.links
        if (links.canConnect) {
            head("My other devices")
            val known by links.known.collectAsStateWithLifecycle()
            val up by links.up.collectAsStateWithLifecycle()
            val sharing by links.sharing.collectAsStateWithLifecycle()
            known.forEach { k ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        line(Icons.Default.Devices, k.name, null, up[k.id]?.let { "Connected, ${it.label}" } ?: "Not connected", current = here is Place.Folder && here.location.authority == k.id, menu = {
                            entry("Open") { close(); model.openDevice(k.id) }; line(); entry("Forget…") { close(); model.dialog = Dialog.ForgetDevice(k.id) }
                        }) { close(); model.openDevice(k.id) }
                    }
                    IconButton({ close(); model.dialog = Dialog.ForgetDevice(k.id) }) { Icon(Icons.Default.Close, "Forget ${k.name}", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
            line(Icons.Default.Add, "Connect a device", null) { close(); model.dialog = Dialog.ConnectDevice }
            if (known.isNotEmpty()) Row(
                Modifier.fillMaxWidth().clickable { links.setSharing(!sharing) }.heightIn(min = 52.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Let my devices connect", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(sharing, { links.setSharing(it) })
            }
        }
        head("Network")
        val servers by model.graph.servers.servers.collectAsStateWithLifecycle()
        servers.forEach { s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    line(Icons.Default.Dns, s.name, null, s.kind, current = model.pane.folder?.authority == s.id, menu = {
                        entry("Open") { close(); model.openServer(s) }
                        entry("Open in a new tab") { close(); model.addTab(); model.openServer(s) }
                        if (model.hasTerminal(s.at("/"))) entry(terminalLabel(s.at("/"))) { close(); model.openSsh(s, s.start.ifBlank { null }) }
                        line()
                        copyAddress(s.at(s.start))
                        entry("Edit…") { close(); model.dialog = Dialog.EditServer(s) }
                        entry("Remove…") { close(); model.dialog = Dialog.RemoveServer(s) }
                    }) { close(); model.openServer(s) }
                }
                IconButton({ close(); model.dialog = Dialog.EditServer(s) }) { Icon(Icons.Default.Edit, "Edit ${s.name}", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        line(Icons.Default.Add, "Add a server", null) { close(); model.dialog = Dialog.EditServer(null) }
        head("App")
        line(Icons.Default.Settings, "Settings", null) { close(); onSettings() }
    }
}

/** Top of the start screen: one tap to any favorite or storage, unless the sidebar is already showing them. */
@Composable
fun HomeHeader(model: BrowserModel, prefs: Prefs, shell: Shell, shortcuts: Boolean) {
    @Composable
    fun card(icon: ImageVector, text: String, l: Location, volume: Volume? = null) = MenuArea(model, { favorite(l, prefs) { if (volume != null) model.pane.go(Place.Folder(l)) else model.openFavorite(shell, l) } }) { Surface(
        onClick = { if (volume != null) model.pane.go(Place.Folder(l)) else model.openFavorite(shell, l) }, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = kindColor(org.folderworx.vfs.FileKind.FOLDER, LocalDark.current))
            Spacer(Modifier.width(8.dp))
            Column {
                Text(text, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (volume != null && volume.total > 0) Text(
                    "${formatSize(volume.free)} free of ${formatSize(volume.total)}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                )
            }
        }
    } }
    Column {
        if (shortcuts && prefs.favorites.isNotEmpty()) SectionTitle("Favorites")
        if (shortcuts) FlowRow(
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            prefs.favorites.forEach { card(iconFor(it), nameOf(it, model), it) }
            rememberVolumes(model).forEach { card(if (it.removable) Icons.Default.SdCard else model.graph.platform.deviceIcon, it.name, it.location, it) }
        }
        SectionTitle(if (model.pane.recent.isEmpty() && !model.pane.loading) "No recent files" else "Recent files")
    }
}

@Composable
fun BinList(pane: PaneModel, modifier: Modifier, menu: (Offset) -> Unit) {
    val graph = LocalGraph.current
    if (pane.trashed.isEmpty() && !pane.loading) {
        Column(modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text("The trash is empty.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    LazyColumn(modifier.onRightClick { pane.selection = emptySet(); menu(it) }) {
        items(pane.trashed, key = { it.id }) { t ->
            val on = t.entry.location in pane.selection
            Row(
                Modifier.fillMaxWidth().background(if (on) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                    .onRightClick { if (t.entry.location !in pane.selection) pane.selection = setOf(t.entry.location); menu(it) }
                    .clickable { pane.toggle(t.entry.location) }.heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FileIcon(t.entry, 40.dp)
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(t.original.name, style = MaterialTheme.typography.bodyLarge)
                    Text("From ${placeOf(t.original, graph)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Deleted ${formatDate(t.deletedAt)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
