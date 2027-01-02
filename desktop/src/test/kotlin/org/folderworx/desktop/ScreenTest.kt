package org.folderworx.desktop

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.runBlocking
import org.folderworx.ui.BrowserModel
import org.folderworx.ui.Place
import org.folderworx.vfs.Location
import org.jetbrains.skia.EncodedImageFormat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.EventQueue
import java.io.File

/** The whole window, drawn in memory and used with a pretend mouse and keyboard. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class ScreenTest {
    @get:Rule val tmp = TemporaryFolder()
    /** In full: on Windows it may come with a short name like "RUNNER~1", which the app never shows. */
    private val root by lazy { tmp.root.toPath().toRealPath().toFile() }
    private val home by lazy { File(root, "home").also { h ->
        for (d in listOf("Documents/Taxes", "Pictures", "Music")) File(h, d).mkdirs()
        File(h, "notes.txt").writeText("hello"); File(h, "lease.pdf").writeText("x".repeat(5000)); File(h, "song.mp3").writeText("x"); File(h, ".hidden").writeText("x")
        for (i in 1..30) File(h, "Documents/file %02d.txt".format(i)).writeText("$i")
    } }
    private var dark = false
    private val graph by lazy { DesktopGraph(DesktopPlatform { dark }, home.path, File(tmp.root, "c"), File(tmp.root, "d"), File(tmp.root, "k"), pc, connects = false) }
    /** With a trash of its own: nothing here may come near that of whoever runs this. */
    private val pc by lazy {
        if (!Location.isWindows) LinuxPc(File(tmp.root, "Trash")) { listOf(Mount("/dev/x", "/", "ext4", true)) }
        else object : Pc by Pc.here { override fun trash(files: org.folderworx.vfs.LocalFileSystem) = org.folderworx.ops.FolderTrash(files) { listOf(Location.local(root.path).path) } }
    }
    private lateinit var model: BrowserModel
    private lateinit var scene: ImageComposeScene
    private lateinit var shell: DesktopShell
    private var width = 1180
    private var clock = 0L

    private fun <T> ui(block: () -> T): T { var r: Result<T>? = null; EventQueue.invokeAndWait { r = runCatching(block) }; return r!!.getOrThrow() }

    private fun start(w: Int = 1180, h: Int = 760, density: Float = 1f) {
        width = w
        ui {
            model = BrowserModel(graph)
            shell = DesktopShell(graph, model::say) {}
            scene = ImageComposeScene((w * density).toInt(), (h * density).toInt(), Density(density), kotlinx.coroutines.Dispatchers.Main) { App(graph, model, shell, Location.local(home.path)) }
        }
        until("the folder") { text("lease.pdf") != null }
    }
    @After fun end() { if (::scene.isInitialized) ui { scene.close() } }

    private fun frame() = ui { clock += 16_000_000; scene.render(clock) }
    private fun settle() = repeat(30) { frame(); Thread.sleep(3) }
    private fun until(what: String, ok: () -> Boolean) {
        val end = System.nanoTime() + 8_000_000_000
        while (true) { frame(); if (ui(ok)) break; if (System.nanoTime() > end) { shot("failed"); error("never came: $what; shown: ${ui { nodes().mapNotNull(::words) }}") }; Thread.sleep(10) }
        settle()
    }
    private fun nodes(): List<SemanticsNode> = scene.semanticsOwners.flatMap { o -> ArrayList<SemanticsNode>().also { l -> fun walk(n: SemanticsNode) { l += n; n.children.forEach(::walk) }; walk(o.unmergedRootSemanticsNode) } }
    private fun words(n: SemanticsNode) = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: n.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("") ?: n.config.getOrNull(SemanticsProperties.EditableText)?.text
    private fun text(s: String): SemanticsNode? = nodes().lastOrNull { words(it) == s }
    private fun middle(s: String): Offset = ui { (text(s) ?: error("“$s” is not shown: ${nodes().mapNotNull(::words)}")).boundsInRoot.center }

    private fun click(at: Offset, times: Int = 1, button: PointerButton = PointerButton.Primary, ctrl: Boolean = false, shift: Boolean = false) {
        val k = PointerKeyboardModifiers(isCtrlPressed = ctrl, isShiftPressed = shift)
        val held = PointerButtons(isPrimaryPressed = button == PointerButton.Primary, isSecondaryPressed = button == PointerButton.Secondary, isBackPressed = button == PointerButton.Back)
        clock += 1_000_000_000
        ui { scene.sendPointerEvent(PointerEventType.Move, at, timeMillis = clock / 1_000_000, keyboardModifiers = k) }
        repeat(times) {
            ui { scene.sendPointerEvent(PointerEventType.Press, at, timeMillis = clock / 1_000_000, buttons = held, keyboardModifiers = k, button = button) }
            frame()
            ui { scene.sendPointerEvent(PointerEventType.Release, at, timeMillis = clock / 1_000_000, buttons = PointerButtons(), keyboardModifiers = k, button = button) }
            repeat(3) { frame() }
        }
        settle()
    }
    private fun click(s: String, times: Int = 1, button: PointerButton = PointerButton.Primary, ctrl: Boolean = false, shift: Boolean = false) = click(middle(s), times, button, ctrl, shift)
    private fun key(k: Key, char: Char? = null, ctrl: Boolean = false, shift: Boolean = false, alt: Boolean = false) {
        for (t in listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) ui {
            val e = KeyEvent(k, t, char?.code ?: 0xffff, isCtrlPressed = ctrl, isShiftPressed = shift, isAltPressed = alt, nativeEvent = java.awt.event.KeyEvent(javax.swing.JPanel(), if (t == KeyEventType.KeyDown) java.awt.event.KeyEvent.KEY_PRESSED else java.awt.event.KeyEvent.KEY_RELEASED, 0, (if (ctrl) 128 else 0) + (if (shift) 64 else 0) + (if (alt) 512 else 0), (k.keyCode shr 32).toInt(), char ?: '\uffff'))
            before(e, model)
            if (!scene.sendKeyEvent(e)) after(e, model, shell)
        }
        if (char != null) ui { scene.sendKeyEvent(KeyEvent(Key.Unknown, KeyEventType.Unknown, char.code, nativeEvent = java.awt.event.KeyEvent(javax.swing.JPanel(), java.awt.event.KeyEvent.KEY_TYPED, 0, 0, 0, char))) }
        settle()
    }
    private fun shot(name: String) { settle(); ui { scene.render(clock).encodeToData(EncodedImageFormat.PNG)!!.bytes }.let { File("build/shots").apply { mkdirs() }.resolve("$name.png").writeBytes(it) } }
    private val chosen get() = ui { model.pane.selection.map { it.name }.sorted() }
    private val folder get() = ui { model.pane.folder?.path?.removePrefix(Location.local(home.path).path) }

    @Test fun mouse() {
        start()
        shot("home")
        click("lease.pdf"); assertEquals(listOf("lease.pdf"), chosen)
        shot("selected")
        click("notes.txt"); assertEquals(listOf("notes.txt"), chosen)
        click("lease.pdf", ctrl = true); assertEquals(listOf("lease.pdf", "notes.txt"), chosen)
        click("lease.pdf", ctrl = true); assertEquals(listOf("notes.txt"), chosen)
        click("lease.pdf"); click("song.mp3", shift = true); assertEquals(listOf("lease.pdf", "notes.txt", "song.mp3"), chosen)
        click("notes.txt", button = PointerButton.Secondary); assertEquals("a right click keeps the selection", 3, chosen.size)
        shot("menu")
        assertTrue(ui { text("Cut") != null && text("Share") == null })
        click(Offset(1100f, 650f)); assertTrue(ui { text("Cut") == null })
        ui { model.pane.selection = emptySet() }; settle(); click("lease.pdf", button = PointerButton.Secondary); assertEquals(listOf("lease.pdf"), chosen); shot("menu-one"); click(Offset(1100f, 650f))
        click("lease.pdf", button = PointerButton.Secondary); key(Key.Delete); assertTrue("keys are not for what is behind a menu", ui { model.dialog == null })
        key(Key.Escape); assertTrue("Escape closes the menu", ui { text("Cut") == null }); assertEquals("and only that", listOf("lease.pdf"), chosen)
        click(Offset(1100f, 650f), button = PointerButton.Secondary); shot("menu-folder"); assertTrue(ui { text("Folder properties") != null }); click(Offset(1100f, 690f))
        assertEquals("one click does not open", "", folder)
        click(ui { nodes().last { words(it) == "Documents" } .boundsInRoot.center }, times = 2)
        until("Documents") { text("Taxes") != null }
        assertEquals("/Documents", folder)
        click(Offset(600f, 300f), button = PointerButton.Back)
        until("home again") { text("lease.pdf") != null }
        assertEquals("", folder)
    }

    @Test fun keyboard() {
        start()
        key(Key.DirectionDown); key(Key.DirectionDown); assertEquals(1, chosen.size)
        key(Key.DirectionDown, shift = true); assertEquals(2, chosen.size)
        key(Key.A, ctrl = true); assertEquals(6, chosen.size)
        key(Key.H, ctrl = true)
        click("notes.txt"); key(Key.F2); assertTrue(ui { model.dialog != null }); shot("rename"); ui { model.dialog = null }
        until("closed") { model.dialog == null }
        click("notes.txt"); key(Key.Delete)
        until("the trash") { model.dialog != null || !File(home, "notes.txt").exists() }
        shot("delete")
        click("Move to trash")
        until("it is gone") { !File(home, "notes.txt").exists() && text("notes.txt") == null }
        assertEquals("hello", tmp.root.walk().single { it.name == "notes.txt" }.readText())
        ui { model.pane.go(Place.Bin) }
        until("the trash list") { text("notes.txt") != null }
        shot("trash")
    }

    @Test fun typingSearches() {
        start()
        key(Key.L, 'l'); key(Key.E, 'e'); key(Key.A, 'a')
        until("the search") { model.pane.query == "lea" }
        until("what was found") { text("lease.pdf") != null && text("song.mp3") == null }
        shot("search")
        key(Key.Escape)
    }

    @Test fun address() {
        start()
        fun type(s: String) = ui { model.pane.address = androidx.compose.ui.text.input.TextFieldValue(s) }.also { settle() }
        click(Offset(900f, 80f)); until("the field") { model.inAddress }
        assertEquals(home.path, ui { model.pane.address?.text }); shot("address")
        // Letters go into it, not into the search, and replace what is selected.
        key(Key.X, 'x'); assertEquals("x", ui { model.pane.address?.text }); assertEquals("", ui { model.pane.query })
        key(Key.Escape); assertEquals(null, ui { model.pane.address }); assertEquals("", folder)
        key(Key.L, ctrl = true); until("the field again") { model.inAddress }
        type("~/Documents/"); key(Key.Enter); until("Documents") { text("file 01.txt") != null }
        assertEquals("/Documents", folder); assertFalse(ui { model.typing })
        click("Type an address"); type("nowhere"); key(Key.Enter); settle()
        assertEquals("a mistake can be corrected", "nowhere", ui { model.pane.address?.text })
        type("Taxes"); key(Key.Enter); until("Taxes") { model.pane.folder?.name == "Taxes" }
        click("Type an address"); type(home.path + "/lease.pdf"); click("Go"); until("the file") { chosenNow() == listOf("lease.pdf") }
        key(Key.L, ctrl = true); type("sftp://me:secret@nas.example/srv"); key(Key.Enter); until("a new server") { text("Add a server") != null && text("sftp://me@nas.example/srv") != null }
        shot("address-new")
    }
    /** A real server, typed by its address: first the questions, then the place itself, and then another one there. */
    @Test fun serverAddress() {
        org.junit.Assume.assumeTrue(System.getenv("FWX_TEST_SERVERS") != null)
        start()
        fun go(s: String) { key(Key.L, ctrl = true); until("the field") { model.inAddress }; ui { model.pane.address = androidx.compose.ui.text.input.TextFieldValue(s) }; settle(); key(Key.Enter) }
        ui { graph.servers.save(org.folderworx.net.Server("s1", "sftp", "", "127.0.0.1", 2222, "tester"), org.folderworx.net.Secrets("secret")) }
        go("sftp://127.0.0.1/etc/ssh")
        until("who the server is") { model.dialog is org.folderworx.ui.Dialog.Connection }
        click("Trust and connect"); until("the folder there") { text("sshd_config") != null }
        key(Key.L, ctrl = true); until("the field") { model.inAddress }
        assertEquals("sftp://tester@127.0.0.1:2222/etc/ssh", ui { model.pane.address?.text }); shot("address-server"); key(Key.Escape)
        go("sftp://tester@127.0.0.1:2222/usr/share"); until("the next") { model.pane.folder?.path == "/usr/share" }
        go("lib/../../lib"); until("from there") { model.pane.folder?.path == "/usr/lib" }
        assertEquals("s1", ui { model.pane.folder?.authority })
    }

    /** Only asks; nothing is started here. */
    @Test fun whichTerminal() {
        start()
        click("Documents", button = PointerButton.Secondary); assertTrue(ui { text("Open in terminal") != null }); key(Key.Escape)
        ui { model.dialog = org.folderworx.ui.Dialog.ChooseTerminal(listOf("a.desktop" to "Terminator", "b.desktop" to "Konsole").map { org.folderworx.ui.AppChoice(it.first, it.second, null) }) { a -> model.say("chosen ${a.id}") } }
        until("the question") { text("Which terminal?") != null }; shot("terminal")
        click("Terminator"); until("the answer") { text("chosen a.desktop") != null }
        ui { model.settings = true }; settle(); shot("terminal-settings")
    }

    @Test fun textFieldMenu() {
        dark = true; start()
        key(Key.L, ctrl = true); until("the field") { model.inAddress }
        click(Offset(500f, 80f), button = PointerButton.Secondary); shot("menu-text")
        assertTrue("${ui { nodes().mapNotNull(::words) }.takeLast(12)}", ui { text("Copy") != null && text("Paste") != null })
    }

    /** Everything that can be clicked has a menu, and no other reaction to the right button. */
    @Test fun rightClicks() {
        File(home, "Empty").mkdirs()
        // Not those of whoever runs this, who may have none.
        runBlocking { graph.settings.setFavorites(listOf("Documents", "Pictures").map { Location.local(home.path + "/$it") }) }
        start()
        fun menu(at: Offset, vararg expected: String) {
            val before = ui { model.pane.place }
            click(at, button = PointerButton.Secondary)
            for (e in expected) assertTrue("“$e” at $at, shown: ${ui { nodes().mapNotNull(::words) }.takeLast(14)}", ui { text(e) != null })
            assertEquals("only the menu", before, ui { model.pane.place }); assertEquals(null, ui { model.pane.address })
            assertTrue(ui { model.closeMenu != null })
            key(Key.Escape); until("closed") { model.closeMenu == null }
        }
        fun side(s: String) = ui { nodes().first { words(it) == s }.boundsInRoot.center }
        menu(side("Recent files"), "Open in a new tab")
        menu(side("Pictures"), "Open side by side", "Copy address", "Remove from favorites", "Properties")
        menu(side(if (Location.isWindows) ui { nodes().mapNotNull(::words).first { it.endsWith("(C:)") } } else "Whole disk"), "Storage used", "Add to favorites")
        menu(side("Trash"), "Empty trash…")
        menu(middle("Size"), "Sort by size", "Reverse the order")
        click("Empty", 2); until("nothing") { text("This folder is empty.") != null }
        menu(Offset(900f, 600f), "New folder or file…", "Paste", "Copy address")
        menu(middle("This folder is empty."), "New folder or file…")
        menu(middle("Empty"), "Type an address…", "Copy address")
        click(side("Trash"), button = PointerButton.Secondary); click("Open in a new tab"); until("the trash") { model.tabs.size == 2 && model.pane.place == Place.Bin }
        menu(Offset(900f, 500f), "Empty trash…")
        click(ui { nodes().last { words(it) == "Empty" }.boundsInRoot.center }, button = PointerButton.Secondary); shot("menu-tab"); click("Close the others"); until("one tab") { model.tabs.size == 1 }
        assertEquals("/Empty", folder)
        click(side("Pictures"), button = PointerButton.Secondary); shot("menu-side"); click("Open side by side"); until("two") { model.second?.folder?.name == "Pictures" }
        assertEquals("/Empty", folder)
    }
    private fun chosenNow() = model.pane.selection.map { it.name }

    @Test fun looks() {
        dark = true; start(900, 600, 2f); shot("dark-double")
        ui { scene.close() }
        dark = false; start(420, 700); shot("narrow")
    }

    /** The wheel once pulled the touch version's refresh button over the list. */
    @Test fun wheel() {
        start()
        repeat(80) { File(home, "Documents/more $it.txt").writeText("x") }
        ui { model.pane.go(Place.Folder(Location.local(home.path + "/Documents"))) }
        until("Documents") { text("file 01.txt") != null }
        // The place in the middle above which the button hung: nothing but the background.
        fun middle() = ui { val b = org.jetbrains.skia.Bitmap.makeFromImage(scene.render(clock)); (260..380).map { y -> b.getColor(719, y) }.toSet() }
        fun turn(by: Float, steps: Int) = repeat(steps) {
            clock += 8_000_000
            ui { scene.sendPointerEvent(PointerEventType.Scroll, Offset(700f, 400f), scrollDelta = Offset(0f, by), timeMillis = clock / 1_000_000) }
            frame()
        }
        val before = middle()
        turn(3f, 20); assertTrue("it scrolls", ui { text("file 01.txt") == null })
        turn(-6f, 40); shot("wheel"); assertTrue("and back", ui { text("file 01.txt") != null })
        // The row under the pointer is a little darker.
        assertTrue("nothing hangs over the list", (middle() - before).size <= 1)
    }

    @Test fun boxSelection() {
        start()
        ui { model.pane.go(Place.Folder(Location.local(home.path + "/Documents"))) }
        until("Documents") { text("file 01.txt") != null }
        val a = middle("file 01.txt").copy(x = width - 30f); val b = middle("file 04.txt").copy(x = 700f)
        fun send(t: PointerEventType, p: Offset, down: Boolean) { clock += 50_000_000; ui { scene.sendPointerEvent(t, p, timeMillis = clock / 1_000_000, buttons = PointerButtons(isPrimaryPressed = down), button = if (t == PointerEventType.Move) null else PointerButton.Primary) }; frame() }
        send(PointerEventType.Move, a, false); send(PointerEventType.Press, a, true)
        for (i in 1..10) send(PointerEventType.Move, a + (b - a) * (i / 10f), true)
        shot("box")
        send(PointerEventType.Release, b, false); settle()
        assertEquals((1..4).map { "file 0$it.txt" }, chosen)
    }
}
