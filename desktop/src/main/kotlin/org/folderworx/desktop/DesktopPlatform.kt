package org.folderworx.desktop

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTransferAction
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.DragAndDropTransferable
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.platform.ClipEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import org.folderworx.net.Found
import org.folderworx.net.askWindows
import org.folderworx.net.knock
import org.folderworx.ui.BrowserModel
import org.folderworx.ui.Clipboard
import org.folderworx.ui.DraggedFiles
import org.folderworx.ui.Library
import org.folderworx.ui.Permission
import org.folderworx.ui.Platform
import org.folderworx.ui.Shell
import org.folderworx.ui.readAtMost
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location
import java.awt.FileDialog
import java.awt.datatransfer.StringSelection
import java.io.File
import java.net.DatagramSocket

/** What goes back when asked to: the one shown last goes first. */
object BackStack {
    private class Step(val enabled: () -> Boolean, val back: () -> Unit)
    private val steps = mutableStateListOf<Any>()

    @Composable fun Handler(enabled: Boolean, back: () -> Unit) {
        val on by rememberUpdatedState(enabled)
        val now by rememberUpdatedState(back)
        DisposableEffect(Unit) {
            val s = Step({ on }, { now() })
            steps += s
            onDispose { steps -= s }
        }
    }

    fun back(): Boolean = (steps.lastOrNull { (it as Step).enabled() } as Step?)?.let { it.back(); true } ?: false
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
class DesktopPlatform(private val drawDark: () -> Boolean = { SystemLook.dark }) : Platform {
    override val name get() = "Linux"
    override val version get() = VERSION
    override val deviceIcon get() = Icons.Default.Computer
    override val deviceTitle get() = "This PC"
    override val unreadable get() = "They belong to the system or to other people."
    override val libraries = listOf(
        Library("libarchive", "Reads archives", "BSD-2-Clause", "https://libarchive.org"),
        Library("JNA", "Reaches the system’s own functions", "Apache-2.0", "https://github.com/java-native-access/jna"),
        Library("dbus-java", "Talks to the desktop, © David M. and others", "MIT", "https://github.com/hypfvieh/dbus-java"),
        Library("Compose Multiplatform and Skia", "Interface on the PC", "Apache-2.0, Skia: BSD-3-Clause", "https://www.jetbrains.com/compose-multiplatform/"),
    )
    override val tap get() = "click"
    override val hasMouse get() = true
    override val canShare get() = false
    @Composable override fun isDark() = drawDark()

    override val hasWallpaperColors get() = false
    @Composable override fun wallpaperColors(dark: Boolean) = throw UnsupportedOperationException()

    @Composable override fun BackHandler(enabled: Boolean, back: () -> Unit) = BackStack.Handler(enabled, back)

    override fun clip(text: String) = ClipEntry(StringSelection(text))
    override fun offer(files: Clipboard?) = SystemClipboard.offer(files)
    override fun offered() = SystemClipboard.files()
    override fun watch(path: String, changed: () -> Unit) = Watch.start(path, changed)

    @Composable override fun filePicker(limit: Int, picked: (ByteArray) -> Unit): () -> Unit {
        val done by rememberUpdatedState(picked)
        return {
            val d = FileDialog(null as java.awt.Frame?, "Choose a file", FileDialog.LOAD)
            d.directory = Folders.own.firstOrNull()?.path ?: Folders.home
            d.isVisible = true
            d.files.firstOrNull()?.let { f -> done(runCatching { f.inputStream().use { it.readAtMost(limit) } }.getOrDefault(ByteArray(0))) }
        }
    }

    @Composable override fun localNetwork(answered: () -> Unit) = Permission(true) {}

    override fun discover(): Flow<Found?> = callbackFlow {
        val socket = runCatching { DatagramSocket().apply { soTimeout = 1000 } }.getOrNull()
        if (socket != null) launch(Dispatchers.IO) { askWindows(socket) { trySend(it) } }
        launch(Dispatchers.IO) { knock { trySend(it) }; trySend(null) }
        awaitClose { socket?.close() }
    }

    override fun drives() = emptyList<Location>()
    override fun driveName(l: Location) = l.name
    override fun forgetDrive(l: Location) {}
    @Composable override fun drivePicker(picked: (Location?) -> Unit): (() -> Unit)? = null

    override val canPin get() = false
    override fun pin(l: Location, name: String) = false

    /** What the mouse is carrying, if it came from here. */
    @Volatile private var carried: DraggedFiles? = null
    @Composable override fun dragStarter(): (List<Entry>) -> Unit = {}
    override fun dragSource(files: () -> List<Entry>): Modifier = Modifier.dragAndDropSource { _ ->
        val l = files()
        if (l.isEmpty()) return@dragAndDropSource null
        carried = DraggedFiles(l.map { it.location })
        // Other programs get local files. They can only copy, so nothing disappears by accident.
        val t = FilesTransfer(l.filter { it.location.isLocal }.map { File(it.location.path) }, false)
        DragAndDropTransferData(DragAndDropTransferable(t), listOf(DragAndDropTransferAction.Copy), onTransferCompleted = { carried = null })
    }
    override fun dragged(event: DragAndDropEvent) = carried

    @Composable override fun DeviceDialog(model: BrowserModel, close: () -> Unit) = DesktopDeviceDialog(model, (model.graph as DesktopGraph).radio.takeIf { it.exists }, close)

    companion object { val VERSION: String = System.getProperty("folderworx.version") ?: "development" }
}

@OptIn(ExperimentalComposeUiApi::class)
class DesktopShell(private val graph: DesktopGraph, private val say: (String) -> Unit, private val end: () -> Unit) : Shell {
    override fun openText(l: Location) {
        val app = graph.opener.textEditor()
        if (app == null || !graph.opener.start(app, l.path)) say("There is no text editor on this computer.")
    }
    override fun open(e: Entry, app: String): Boolean = e.location.isLocal && graph.opener.start(app, e.location.path)
    override fun share(entries: List<Entry>) {}
    override fun accept(event: DragAndDropEvent): (() -> List<Location>)? = FilesTransfer.read(event.awtTransferable)?.let { c -> { c.items } }
    override fun finish() = end()
    override fun deliver(files: List<Location>) {}
    override fun save(to: Location) {}
}
