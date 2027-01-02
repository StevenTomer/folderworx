package org.folderworx.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.folderworx.ui.BrowserModel
import org.folderworx.ui.Shell
import org.folderworx.ui.pressed
import org.folderworx.ui.titleOf
import org.folderworx.vfs.Location
import org.folderworx.vfs.file
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.isTraySupported
import kotlinx.coroutines.flow.MutableSharedFlow
import org.folderworx.ops.JobState
import org.folderworx.ui.Place
import org.jetbrains.skia.Image
import kotlin.system.exitProcess
import java.io.File
import java.util.Properties

private class Spot(private val file: File) {
    private val p = Properties().apply { runCatching { file.inputStream().use(::load) } }
    private fun n(k: String) = p.getProperty(k)?.toFloatOrNull()
    /** What is free between the panels, a little less for the frame. At first there is nothing to go by, later the screen may be a smaller one. */
    private val room = runCatching { java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }.getOrNull()
    private fun fit(wanted: Float, least: Float, most: Int?) = wanted.coerceAtMost((most ?: 10_000) - 40f).coerceAtLeast(least).dp
    val size = DpSize(fit(n("width") ?: 1180f, 360f, room?.width), fit(n("height") ?: 760f, 300f, room?.height))
    val position = n("x")?.let { x -> n("y")?.let { y -> WindowPosition(x.dp, y.dp) } }?.takeIf(::onScreen) ?: WindowPosition.PlatformDefault
    val placement = if (p.getProperty("large") == "true") WindowPlacement.Maximized else WindowPlacement.Floating

    /** The screen it was on may be gone. */
    private fun onScreen(w: WindowPosition) = runCatching { java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.any { it.defaultConfiguration.bounds.contains(w.x.value.toInt() + 100, w.y.value.toInt() + 20) } }.getOrDefault(false)

    fun keep(size: DpSize, at: WindowPosition, placement: WindowPlacement) {
        p.setProperty("large", "${placement != WindowPlacement.Floating}")
        if (placement == WindowPlacement.Floating) {
            p.setProperty("width", "${size.width.value}"); p.setProperty("height", "${size.height.value}")
            if (at.isSpecified) { p.setProperty("x", "${at.x.value}"); p.setProperty("y", "${at.y.value}") }
        }
        runCatching { file.parentFile.makePrivateFolder(); file.outputStream().use { p.store(it, null) } }
    }
}

/** Typing a letter or digit starts a search. The key itself still goes its way, into the search field. */
fun before(k: KeyEvent, model: BrowserModel) {
    if (k.type == KeyEventType.KeyDown && !model.covered && !model.typing && !k.isCtrlPressed && !k.isAltPressed && !k.isMetaPressed && k.utf16CodePoint.let { it < 0xffff && Character.isLetterOrDigit(it) }) model.searchNow()
}

/** Keys that nothing in the window wanted. */
fun after(k: KeyEvent, model: BrowserModel, shell: Shell): Boolean = when {
    k.type != KeyEventType.KeyDown -> false
    k.key == Key.Escape && model.closeMenu != null -> { model.closeMenu?.invoke(); true }
    model.pressed(k, shell) -> true
    k.key == Key.Escape && model.dialog == null && model.graph.jobs.question.value == null -> BackStack.back()
    k.key == Key.Q && k.isCtrlPressed -> { shell.finish(); true }
    else -> false
}

fun main(arguments: Array<String>) {
    // The name the desktop uses to find the window's icon and group.
    runCatching { java.awt.Toolkit.getDefaultToolkit().let { t -> t.javaClass.getDeclaredField("awtAppClassName").apply { isAccessible = true }.set(t, "folderworx") } }
    val asked = arguments.firstOrNull { !it.startsWith("-") }?.let(::placeFor)
    val calls = MutableSharedFlow<String>(extraBufferCapacity = 8)
    if (!OneCopy(Folders.data).claim(asked?.toString().orEmpty()) { calls.tryEmit(it) }) exitProcess(0)
    val graph = DesktopGraph()
    val start = asked
    Runtime.getRuntime().addShutdownHook(Thread { graph.close() })
    graph.warmUp()
    application {
        val spot = remember { Spot(File(graph.configFolder, "window")) }
        val state = rememberWindowState(spot.placement, position = spot.position, size = spot.size)
        val model = remember { BrowserModel(graph) }
        var shown by remember { mutableStateOf(true) }
        var ending by remember { mutableStateOf(false) }
        val jobs by graph.jobs.jobs.collectAsState()
        val busy = jobs.any { it.state == JobState.RUNNING || it.state == JobState.WAITING }
        val tray = remember { isTraySupported }
        // Copies that are still running are finished first. Devices can only go on connecting if there is an icon to come back from.
        fun finish() { graph.borrowed.look(hurry = true); shown = false; ending = !(tray && graph.keepsRunning) }
        if (ending && !busy) LaunchedEffect(Unit) { exitApplication() }
        fun show() { ending = false; shown = true; state.isMinimized = false }
        // Something was saved in another program, and now there is a question.
        LaunchedEffect(Unit) { graph.saveQuestion.collect { if (it != null) show() } }
        val shell = remember { DesktopShell(graph, model::say, ::finish) }
        val icon = remember { painterResource() }
        if (tray && (graph.keepsRunning || !shown)) Tray(icon, tooltip = if (busy) "FolderWorX is copying" else "FolderWorX", onAction = ::show) {
            Item("Open FolderWorX", onClick = ::show)
            Item("Quit", onClick = { ending = true; shown = false })
        }
        Window(
            ::finish, state, visible = shown, icon = icon, title = if (model.tabs.isEmpty()) "FolderWorX" else titleOf(model.pane.place, model) + " – FolderWorX",
            onPreviewKeyEvent = { k -> before(k, model); false },
            onKeyEvent = { k -> after(k, model, shell) },
        ) {
            LaunchedEffect(Unit) {
                calls.collect { place ->
                    show()
                    Location.parse(place)?.let { if (!model.covered) { model.addTab(); model.pane.go(Place.Folder(it)) } }
                    window.toFront()
                    window.requestFocus()
                }
            }
            // Whoever has just saved something is looking at that other program.
            LaunchedEffect(Unit) { graph.saveQuestion.collect { if (it != null) window.toFront() } }
            DisposableEffect(Unit) {
                window.minimumSize = java.awt.Dimension(360, 300)
                val l = object : WindowFocusListener {
                    override fun windowGainedFocus(e: WindowEvent) {
                        graph.scope.launch(Dispatchers.IO) {
                            SystemLook.refresh()
                            graph.platform.offered()?.let { c -> launch(Dispatchers.Main) { model.clipboard = c } }
                            graph.index.refresh(600_000)
                        }
                    }
                    override fun windowLostFocus(e: WindowEvent) {}
                }
                window.addWindowFocusListener(l)
                onDispose { window.removeWindowFocusListener(l) }
            }
            LaunchedEffect(Unit) {
                // The window manager can change a new window by the width of its frame. That is not for keeping, or it would shrink each time.
                kotlinx.coroutines.delay(1500)
                val first = state.size
                val firstAt = state.position
                snapshotFlow { Triple(state.size, state.position, state.placement) }.collectLatest { (s, p, x) ->
                    kotlinx.coroutines.delay(300)
                    withContext(Dispatchers.IO) { spot.keep(if (s == first) spot.size else s, if (p == firstAt && spot.position.isSpecified) spot.position else p, x) }
                }
            }
            App(graph, model, shell, start)
        }
    }
    exitProcess(0)
}

private fun placeFor(argument: String): Location? {
    val l = (if (argument.startsWith("file:")) runCatching { Location.local(File(java.net.URI(argument)).path) }.getOrNull() else Location.parse(argument)) ?: Location.local(File(argument).absolutePath)
    return if (l.isLocal && l.file.isFile) l.parent else l
}

private fun painterResource() = BitmapPainter(Image.makeFromEncoded(DesktopGraph::class.java.getResourceAsStream("/folderworx.png")!!.readBytes()).toComposeImageBitmap())
