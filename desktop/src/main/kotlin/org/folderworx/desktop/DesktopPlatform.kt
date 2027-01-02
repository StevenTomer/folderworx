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
import org.folderworx.vfs.file
import java.awt.FileDialog
import java.awt.datatransfer.StringSelection
import java.io.File
import java.util.concurrent.CompletableFuture
import java.net.DatagramSocket
import java.net.NetworkInterface
import java.net.StandardSocketOptions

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
    /** Finds what announces itself on the network. */
    var lan: DesktopLan? = null
    /** Brings files here that other programs are to get. */
    var fetch: ((List<Location>) -> CompletableFuture<List<File>>)? = null

    override val name get() = Pc.here.name
    override val version get() = VERSION
    override val deviceIcon get() = Icons.Default.Computer
    override val deviceTitle get() = "This PC"
    override val unreadable get() = "They belong to the system or to other people."
    override val libraries = listOf(
        Library("libarchive", "Reads archives", "BSD-2-Clause", "https://libarchive.org"),
        Library("zlib, bzip2, XZ Utils, Zstandard, LZ4, Mbed TLS", "Used by libarchive", "Zlib, bzip2, 0BSD, BSD-3-Clause, BSD-2-Clause, Apache-2.0", "https://libarchive.org"),
        Library("JNA", "Reaches the system’s own functions", "Apache-2.0", "https://github.com/java-native-access/jna"),
        Library("JmDNS", "Finds devices and servers on the network", "Apache-2.0", "https://github.com/jmdns/jmdns"),
        Library("JSON-java", "Reads saved settings", "Public domain", "https://github.com/stleary/JSON-java"),
        Library("OpenJDK", "The Java runtime that comes with the app", "GPL-2.0 with Classpath Exception", "https://openjdk.org"),
        Library("Compose Multiplatform and Skia", "Interface on the PC", "Apache-2.0, Skia: BSD-3-Clause", "https://www.jetbrains.com/compose-multiplatform/"),
    ) + Pc.here.libraries
    override val tap get() = "click"
    override val hasMouse get() = true
    override val canShare get() = false
    @Composable override fun isDark() = drawDark()

    override val hasWallpaperColors get() = false
    @Composable override fun wallpaperColors(dark: Boolean) = throw UnsupportedOperationException()

    @Composable override fun BackHandler(enabled: Boolean, back: () -> Unit) = BackStack.Handler(enabled, back)

    override fun clip(text: String) = ClipEntry(StringSelection(text))
    override val networkWhileHidden get() = true
    override val hasTextEditor get() = false
    override fun offer(files: Clipboard?) = SystemClipboard.offer(files, fetch)
    override fun offered() = SystemClipboard.files()
    override fun watch(path: String, changed: () -> Unit) = Watch.start(path, changed)

    @Composable override fun filePicker(limit: Int, picked: (ByteArray) -> Unit): () -> Unit {
        val done by rememberUpdatedState(picked)
        return {
            val d = FileDialog(java.awt.Frame.getFrames().firstOrNull { it.isShowing }, "Choose a file", FileDialog.LOAD)
            d.directory = Folders.own.firstOrNull()?.file?.path ?: Folders.home
            d.isVisible = true
            d.files.firstOrNull()?.let { f -> done(runCatching { f.inputStream().use { it.readAtMost(limit) } }.getOrDefault(ByteArray(0))) }
        }
    }

    @Composable override fun localNetwork(answered: () -> Unit) = Permission(true) {}

    override fun discover(): Flow<Found?> = callbackFlow {
        val announced = lan?.servers { trySend(it) }
        // A question to everybody only goes out on one network, so each gets its own.
        val sockets = DesktopLan.addresses().mapNotNull { a ->
            runCatching { DatagramSocket(0, a).apply { soTimeout = 1000; NetworkInterface.getByInetAddress(a)?.let { setOption(StandardSocketOptions.IP_MULTICAST_IF, it) } } }.getOrNull()
        }
        for (s in sockets) launch(Dispatchers.IO) { askWindows(s) { trySend(it) } }
        launch(Dispatchers.IO) { knock { trySend(it) }; trySend(null) }
        awaitClose { announced?.close(); sockets.forEach { it.close() } }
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
        val t = FilesTransfer.of(Clipboard(l.map { it.location }, false), fetch)
        DragAndDropTransferData(DragAndDropTransferable(t), listOf(DragAndDropTransferAction.Copy), onTransferCompleted = { carried = null })
    }
    override fun dragged(event: DragAndDropEvent) = carried

    @Composable override fun DeviceDialog(model: BrowserModel, close: () -> Unit) = DesktopDeviceDialog(model, (model.graph as DesktopGraph).radio.takeIf { it.exists }, close)

    companion object { val VERSION: String = System.getProperty("folderworx.version") ?: "development" }
}

@OptIn(ExperimentalComposeUiApi::class)
class DesktopShell(private val graph: DesktopGraph, private val say: (String) -> Unit, private val end: () -> Unit) : Shell {
    override fun open(e: Entry, app: String) = start(e, app) { say("The program did not start.") }

    /** Other programs only know files on this computer, so they get a copy of all others. */
    private fun start(e: Entry, app: String, failed: () -> Unit): Boolean {
        if (e.location.isLocal) return graph.opener.start(app, e.location.path).also { if (!it) failed() }
        if (!graph.opener.has(app)) return false
        graph.borrowed.open(e) { if (Location.isWindows) fromElsewhere(it); if (!graph.opener.start(app, it.path)) failed() }
        return true
    }

    /** Windows then warns before it runs a program that came from a server or another device, as after a download. */
    private fun fromElsewhere(f: File) { if (f.extension.lowercase() in RISKY) runCatching { File(f.path + ":Zone.Identifier").writeText("[ZoneTransfer]\r\nZoneId=3\r\n") } }
    private val RISKY = setOf("exe", "com", "scr", "pif", "msi", "msp", "bat", "cmd", "ps1", "vbs", "vbe", "js", "jse", "wsf", "wsh", "hta", "jar", "lnk", "url", "reg", "cpl", "msc", "appx", "msix", "appinstaller")

    override fun share(entries: List<Entry>) {}
    override fun accept(event: DragAndDropEvent): (() -> List<Location>)? = FilesTransfer.read(event.awtTransferable)?.let { c -> { c.items } }
    override fun finish() = end()
    override fun deliver(files: List<Location>) {}
    override fun save(to: Location) {}
}
