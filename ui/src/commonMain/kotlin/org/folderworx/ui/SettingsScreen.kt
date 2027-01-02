package org.folderworx.ui

import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.folderworx.vfs.shownPath
import org.folderworx.AppGraph
import org.folderworx.data.Prefs
import org.folderworx.data.ThemeChoice

@Composable
fun SettingsScreen(graph: AppGraph, prefs: Prefs, onClose: () -> Unit) {
    var licenses by remember { mutableStateOf(false) }
    if (licenses) return LicensesScreen(graph.platform.libraries) { licenses = false }
    BackHandler { onClose() }
    val home = graph.volumes.internal
    fun set(change: suspend org.folderworx.data.Settings.() -> Unit) { graph.scope.launch { graph.settings.change() } }

    @Composable
    fun line(title: String, note: String? = null, onClick: (() -> Unit)? = null, end: @Composable () -> Unit = {}) = Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).heightIn(min = 56.dp).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        end()
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState())) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Settings", style = MaterialTheme.typography.titleLarge)
        }
        SectionTitle("Appearance")
        Row(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeChoice.entries.forEach { t -> FilterChip(prefs.theme == t, { set { setTheme(t) } }, { Text(if (t == ThemeChoice.SYSTEM) "Same as ${graph.platform.name}" else t.label) }) }
        }
        if (graph.platform.hasWallpaperColors) line("Colors from the wallpaper", onClick = { set { setDynamicColor(!prefs.dynamicColor) } }) { Switch(prefs.dynamicColor, { set { setDynamicColor(it) } }) }
        SectionTitle("Folders")
        line("Show hidden files", "Names that start with a dot", { set { setShowHidden(!prefs.showHidden) } }) { Switch(prefs.showHidden, { set { setShowHidden(it) } }) }
        line("Open at", if (prefs.startFolder == null) "Start screen with recent files" else shownPath(prefs.startFolder.path))
        Row(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(prefs.startFolder == null, { set { setStartFolder(null) } }, { Text("Start screen") })
            FilterChip(prefs.startFolder == home, { set { setStartFolder(home) } }, { Text(graph.volumes.volumeOf(home)?.takeIf { it.location == home }?.name ?: home.name) })
        }
        SectionTitle("Opening files")
        if (graph.platform.hasMouse) line("Open with a single click", "Otherwise one click selects and two open", { set { setSingleClick(!prefs.singleClick) } }) { Switch(prefs.singleClick, { set { setSingleClick(it) } }) }
        line("Forget default apps", if (prefs.openWith.isEmpty()) "None chosen" else prefs.openWith.keys.joinToString { ".$it" }, { set { clearOpenWith() } })
        line("Clear the list of opened files", onClick = { set { clearOpened() } })
        var terminals by remember { mutableStateOf(emptyList<AppChoice>()) }
        LaunchedEffect(Unit) { terminals = withContext(Dispatchers.IO) { graph.opener.terminals().orEmpty() } }
        if (terminals.isNotEmpty()) {
            line("Terminal", "Opens when you choose “Open in terminal” for a folder, or press F4")
            FlowRow(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                terminals.forEach { t -> FilterChip(t.id == prefs.terminal || terminals.size == 1, { set { setTerminal(t.id) } }, { Text(t.label) }) }
            }
        }
        prefs.leavesWifi?.let { on ->
            SectionTitle("My other devices")
            line("Private Wi-Fi with a phone", if (on) "Leaves the Wi-Fi network without asking when it has to" else "Never leaves the Wi-Fi network for it", { set { setLeavesWifi(!on) } }) { Switch(on, { set { setLeavesWifi(it) } }) }
        }
        SectionTitle("About")
        line("Open source licenses", "The libraries FolderWorX is built on", { licenses = true })
        line("FolderWorX ${graph.platform.version}", "Free software under the GNU GPL, version 3. No ads, no tracking.")
    }
}

/** Something FolderWorX is built on. */
class Library(val name: String, val use: String, val license: String, val url: String)

private val libraries = listOf(
    Library("Material Files", "Parts of the SFTP and archive code, © Hai Zhang", "GPL-3.0", "https://github.com/zhanghai/MaterialFiles"),
    Library("smbj", "Windows and Samba shares", "Apache-2.0", "https://github.com/hierynomus/smbj"),
    Library("smbj-rpc", "Lists the shares of a server, © Rapid7", "BSD-3-Clause", "https://github.com/rapid7/smbj-rpc"),
    Library("sshj", "SFTP", "Apache-2.0", "https://github.com/hierynomus/sshj"),
    Library("Apache Commons Net", "FTP, © The Apache Software Foundation", "Apache-2.0", "https://commons.apache.org/proper/commons-net/"),
    Library("OkHttp and Okio", "WebDAV, © Square", "Apache-2.0", "https://square.github.io/okhttp/"),
    Library("Bouncy Castle", "Encryption", "MIT", "https://www.bouncycastle.org"),
    Library("juniversalchardet", "Recognizes text encodings", "MPL-1.1 or GPL-2.0", "https://github.com/albfernandez/juniversalchardet"),
    Library("asn-one", "Used by smbj and sshj, © Jeroen van Erp", "Apache-2.0", "https://github.com/hierynomus/asn-one"),
    Library("MBassador", "Used by smbj, © Benjamin Diedrichsen", "MIT", "https://github.com/bennidi/mbassador"),
    Library("Guava, Commons IO, Commons Lang", "Used by smbj-rpc, © Google and The Apache Software Foundation", "Apache-2.0", "https://github.com/google/guava"),
    Library("SLF4J", "Used by the network libraries", "MIT", "https://www.slf4j.org"),
    Library("Jetpack Compose, AndroidX, Kotlin", "Interface and language", "Apache-2.0", "https://developer.android.com/jetpack"),
)

@Composable
private fun LicensesScreen(more: List<Library>, close: () -> Unit) {
    BackHandler { close() }
    val links = androidx.compose.ui.platform.LocalUriHandler.current
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState())) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Open source licenses", style = MaterialTheme.typography.titleLarge)
        }
        (libraries.take(7) + more + libraries.drop(7)).forEach { l ->
            Column(Modifier.fillMaxWidth().clickable { runCatching { links.openUri(l.url) } }.padding(horizontal = 20.dp, vertical = 10.dp)) {
                Text(l.name, style = MaterialTheme.typography.bodyLarge)
                Text("${l.use}. ${l.license}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
