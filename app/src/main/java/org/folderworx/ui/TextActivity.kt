package org.folderworx.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.LineSeparator
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.EditorSearcher
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.folderworx.FolderWorX
import org.folderworx.ops.Transfer
import org.folderworx.text.Encodings
import org.folderworx.text.LineEnd
import org.folderworx.text.TextFile
import org.folderworx.vfs.ContentFileSystem
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotFoundException
import java.io.IOException
import java.nio.charset.Charset

class TextModel(app: android.app.Application) : AndroidViewModel(app) {
    val graph = (app as FolderWorX).graph
    lateinit var location: Location private set
    var file by mutableStateOf<TextFile?>(null); private set
    var error by mutableStateOf<String?>(null); private set
    var busy by mutableStateOf(false); private set
    var changed by mutableStateOf(false)
    var editing by mutableStateOf(false)
    var wrap by mutableStateOf(true)
    var note by mutableStateOf<String?>(null)
    /** Set when the file on disk is no longer the one that was opened. */
    var overwrite by mutableStateOf<(() -> Unit)?>(null)
    var writable by mutableStateOf(false); private set
    /** Bigger files are shown one part at a time: where this part starts, and where the next one does. */
    var part by mutableLongStateOf(0L); private set
    var next by mutableLongStateOf(0L); private set
    var size by mutableLongStateOf(0L); private set
    private val earlier = ArrayDeque<Long>()
    val inParts get() = size > TextFile.EDIT_LIMIT
    /** Goes up whenever the editor has to show other text. */
    var version by mutableIntStateOf(0); private set
    /** Survives rotation together with the undo history. */
    var content: Content? = null
    private var opened: Entry? = null

    fun begin(l: Location) {
        if (::location.isInitialized) return
        location = l
        load(null)
    }

    fun load(charset: Charset?) = work {
        val e = withContext(Dispatchers.IO) { graph.vfs.stat(location) } ?: throw NotFoundException(location)
        opened = e
        val (text, end) = withContext(Dispatchers.IO) { read(e, charset) }
        next = end
        show(text)
        writable = !inParts && !text.binary && (location.scheme == ContentFileSystem.SCHEME || graph.vfs[location].writable)
        if (text.binary) note = "This does not look like a text file, so it can only be viewed."
        else if (inParts) note = "This file is ${formatSize(size)}. Big files are shown in parts and can’t be edited."
    }

    private fun show(t: TextFile) {
        file = t
        content = null
        changed = false
        version++
    }

    private fun read(e: Entry, charset: Charset?): Pair<TextFile, Long> {
        val fs = graph.vfs[location]
        size = e.size
        if (!inParts) {
            val b = fs.input(location).use { s ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = s.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    // Some sources don't know their size beforehand.
                    if (out.size() > TextFile.EDIT_LIMIT * 4) throw IOException("This file is too big to show.")
                }
                out.toByteArray()
            }
            return TextFile.decode(b, charset) to b.size.toLong()
        }
        val b = ByteArray(PART)
        var n = 0
        fs.open(location).use { h -> while (n < b.size) { val got = h.read(part + n, b, n, b.size - n); if (got <= 0) break; n += got } }
        val known = charset ?: file?.charset ?: TextFile.decode(b.copyOf(TextFile.cut(b, n, Charsets.UTF_8, part + n >= size))).charset
        val end = TextFile.cut(b, n, known, part + n >= size)
        return TextFile.decode(b.copyOf(end), known) to part + end
    }

    fun turn(forward: Boolean) = work {
        if (forward) { earlier.addLast(part); part = next } else part = earlier.removeLastOrNull() ?: 0
        val (text, end) = withContext(Dispatchers.IO) { read(opened!!, file!!.charset) }
        next = end
        show(text)
    }

    fun save(force: Boolean = false, then: () -> Unit = {}): Unit = work {
        val t = file ?: return@work
        val text = content.toString()
        val bytes = t.encode(text)
        if (bytes == null) {
            note = "Some characters can’t be written as ${t.charset.name()}. Choose UTF-8 from the menu and save again."
            return@work
        }
        val now = withContext(Dispatchers.IO) { graph.vfs.stat(location) }
        val was = opened
        if (!force && was != null && location.scheme != ContentFileSystem.SCHEME && (now == null || now.size != was.size || now.modified != was.modified)) {
            overwrite = { save(true, then) }
            return@work
        }
        withContext(Dispatchers.IO) { write(bytes, now) }
        opened = withContext(Dispatchers.IO) { graph.vfs.stat(location) }
        changed = false
        note = "Saved"
        if (location.scheme != ContentFileSystem.SCHEME) graph.jobs.notifyChanged(setOf(location))
        then()
    }

    private fun write(bytes: ByteArray, there: Entry?) {
        if (location.scheme == ContentFileSystem.SCHEME) {
            try {
                (graph.context.contentResolver.openOutputStream(android.net.Uri.parse(location.authority), "wt") ?: throw IOException("The other app did not accept the file.")).use { it.write(bytes) }
            } catch (e: SecurityException) {
                throw IOException("The other app only allows reading this file.", e)
            }
            return
        }
        val fs = graph.vfs[location]
        // A link has to stay a link, so the file behind it is written directly.
        if (there?.isLink == true) return fs.output(location).use { it.write(bytes) }
        // Such servers only take a file over once it is complete, and may keep its old versions and who it is shared with.
        if (location.scheme == Location.DAV || location.scheme == Location.GDRIVE) return fs.output(location, bytes.size.toLong()).use { it.write(bytes) }
        // The old text stays until the new one is complete, even if the connection drops.
        val part = location.parent!!.child(Transfer.partName(location.name))
        val aside = location.parent!!.child(".${location.name}.fwxold")
        try {
            fs.output(part).use { it.write(bytes) }
            if (fs.stat(part)?.size != bytes.size.toLong()) throw IOException("The file did not arrive completely. The old version is still there.")
            if (there != null) {
                runCatching { fs.copyRights(location, part) }
                fs.stat(aside)?.let { fs.delete(aside, false) }
                fs.rename(location, aside)
            }
            try {
                fs.rename(part, location)
            } catch (e: IOException) {
                if (there != null) fs.rename(aside, location)
                throw e
            }
            if (there != null) runCatching { fs.delete(aside, false) }
        } catch (e: IOException) {
            runCatching { fs.delete(part, false) }
            throw e
        }
    }

    /** Written this way from the next save on. */
    fun writeAs(c: Charset) { file = file?.copy(charset = c, bom = false); changed = true }

    private fun work(block: suspend () -> Unit) {
        busy = true
        viewModelScope.launch {
            try {
                block()
            } catch (e: IOException) {
                if (file == null) error = e.message ?: "The file could not be opened." else note = e.message ?: "That did not work."
            } finally {
                busy = false
            }
        }
    }

    private companion object { const val PART = 1_000_000 }
}

class TextActivity : ComponentActivity() {
    private val model: TextModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only this app itself may name a location. Others hand over a content address.
        val l = intent.getStringExtra(EXTRA)?.takeIf { intent.component != null && intent.data == null && intent.getStringExtra(TOKEN) == token }?.let(Location::parse)
            ?: intent.data?.takeIf { it.scheme == "content" }?.let { ContentFileSystem.location(this, it) }
        if (l == null) return finish()
        model.begin(l)
        enableEdgeToEdge()
        setContent {
            val prefs = model.graph.prefs.collectAsStateWithLifecycle().value ?: return@setContent
            val dark = isDark(prefs)
            LaunchedEffect(dark) {
                val clear = android.graphics.Color.TRANSPARENT
                val style = if (dark) androidx.activity.SystemBarStyle.dark(clear) else androidx.activity.SystemBarStyle.light(clear, clear)
                enableEdgeToEdge(style, style)
            }
            FolderWorXTheme(prefs) { Surface(Modifier.fillMaxSize()) { TextScreen(model) { finish() } } }
        }
    }

    companion object {
        private const val EXTRA = "location"
        private const val TOKEN = "token"
        /** Other apps can start this screen, but must not be able to point it at any file they like. */
        private val token = java.util.UUID.randomUUID().toString()

        fun intent(context: Context, l: Location): Intent =
            Intent(context, TextActivity::class.java).putExtra(EXTRA, l.toString()).putExtra(TOKEN, token)
    }
}

@Composable
private fun TextScreen(model: TextModel, close: () -> Unit) {
    var editor by remember { mutableStateOf<CodeEditor?>(null) }
    var searching by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    var charsets by remember { mutableStateOf<Boolean?>(null) }
    var steps by remember { mutableIntStateOf(0) }
    val leave = { if (model.changed) leaving = true else close() }
    BackHandler { if (searching) { searching = false; editor?.searcher?.stopSearch() } else leave() }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(leave) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close") }
            Text((if (model.changed) "• " else "") + model.location.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            if (model.editing) {
                // "steps" makes these look again after every change.
                val undo = steps >= 0 && editor?.canUndo() == true
                val redo = steps >= 0 && editor?.canRedo() == true
                IconButton({ editor?.undo() }, enabled = undo) { Icon(Icons.AutoMirrored.Filled.Undo, "Undo") }
                IconButton({ editor?.redo() }, enabled = redo) { Icon(Icons.AutoMirrored.Filled.Redo, "Redo") }
                IconButton({ model.save() }, enabled = model.changed && !model.busy) { Icon(Icons.Default.Save, "Save") }
            } else {
                IconButton({ searching = true }) { Icon(Icons.Default.Search, "Find") }
                if (model.writable) IconButton({ model.editing = true }) { Icon(Icons.Default.Edit, "Edit") }
            }
            Box {
                var open by remember { mutableStateOf(false) }
                IconButton({ open = true }) { Icon(Icons.Default.MoreVert, "More") }
                DropdownMenu(open, { open = false }) {
                    if (model.editing) DropdownMenuItem({ Text("Find and replace") }, { open = false; searching = true })
                    DropdownMenuItem({ Text(if (model.wrap) "Don’t wrap long lines" else "Wrap long lines") }, { open = false; model.wrap = !model.wrap })
                    DropdownMenuItem({ Text("Read as another encoding…") }, { open = false; charsets = false }, enabled = !model.changed)
                    if (model.writable) DropdownMenuItem({ Text("Save as another encoding…") }, { open = false; charsets = true; model.editing = true })
                }
            }
        }
        if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        model.note?.let { n ->
            Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(n, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    IconButton({ model.note = null }) { Icon(Icons.Default.Close, "Dismiss") }
                }
            }
            if (n == "Saved") LaunchedEffect(n) { kotlinx.coroutines.delay(1500); if (model.note == "Saved") model.note = null }
        }
        if (searching) FindBar(editor, model.editing) { searching = false; editor?.searcher?.stopSearch() }

        val file = model.file
        if (file == null) Text(model.error.orEmpty(), Modifier.weight(1f).padding(24.dp), color = MaterialTheme.colorScheme.error)
        else {
            val c = MaterialTheme.colorScheme
            AndroidView(
                { context ->
                    CodeEditor(context).apply {
                        typefaceText = Typeface.MONOSPACE
                        typefaceLineNumber = Typeface.MONOSPACE
                        setTextSize(14f)
                        setLineNumberMarginLeft(8 * resources.displayMetrics.density)
                        // Guessing the next word is not wanted in a plain text editor.
                        getComponent(io.github.rosemoe.sora.widget.component.EditorAutoCompletion::class.java).isEnabled = false
                        subscribeAlways(ContentChangeEvent::class.java) { e ->
                            if (e.action != ContentChangeEvent.ACTION_SET_NEW_TEXT) model.changed = true
                            steps++
                        }
                        editor = this
                    }
                },
                Modifier.weight(1f).fillMaxWidth(),
                onRelease = { it.release() },
            ) { v ->
                if (v.tag != model.version) {
                    v.tag = model.version
                    val kept = model.content
                    v.setText(kept ?: file.text)
                    model.content = v.text
                    v.lineSeparator = when (file.lineEnd) { LineEnd.LF -> LineSeparator.LF; LineEnd.CRLF -> LineSeparator.CRLF; LineEnd.CR -> LineSeparator.CR }
                }
                v.isEditable = model.editing && !model.busy
                if (v.isWordwrap != model.wrap) v.isWordwrap = model.wrap
                v.colorScheme = scheme(c.surface.toArgb(), c.onSurface.toArgb(), c.onSurfaceVariant.toArgb(), c.surfaceContainer.toArgb(), c.primary.toArgb(), c.primaryContainer.toArgb())
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${file.charset.name()}${if (file.bom) " with BOM" else ""}  ·  ${file.lineEnd.label}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                if (model.inParts) {
                    TextButton({ model.turn(false) }, enabled = model.part > 0 && !model.busy) { Text("Back") }
                    Text("${model.part * 100 / model.size}%", style = MaterialTheme.typography.bodySmall)
                    TextButton({ model.turn(true) }, enabled = model.next < model.size && !model.busy) { Text("Next") }
                }
            }
        }
    }

    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false }, title = { Text("Save your changes?") }, text = { Text("“${model.location.name}” has changes that are not saved yet.") },
        confirmButton = { TextButton({ leaving = false; model.save(then = close) }) { Text("Save") } },
        dismissButton = { Row { TextButton({ leaving = false; close() }) { Text("Discard") }; TextButton({ leaving = false }) { Text("Cancel") } } },
    )
    model.overwrite?.let { go ->
        Ask("The file has changed", "Something else has changed or removed “${model.location.name}” since you opened it. Saving replaces that version with yours.", "Save anyway", { model.overwrite = null }) { go() }
    }
    charsets?.let { forSaving ->
        AlertDialog(
            onDismissRequest = { charsets = null }, title = { Text("Encoding") },
            text = {
                LazyColumn {
                    items(Encodings.common.filter { Charset.isSupported(it) }) { name ->
                        TextButton({ charsets = null; if (forSaving) model.writeAs(Charset.forName(name)) else model.load(Charset.forName(name)) }) { Text(name) }
                    }
                }
            },
            confirmButton = { TextButton({ charsets = null }) { Text("Cancel") } },
        )
    }
}

private fun scheme(back: Int, text: Int, faint: Int, gutter: Int, accent: Int, chosen: Int) = EditorColorScheme().apply {
    setColor(EditorColorScheme.WHOLE_BACKGROUND, back)
    setColor(EditorColorScheme.TEXT_NORMAL, text)
    setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, gutter)
    setColor(EditorColorScheme.LINE_NUMBER, faint)
    setColor(EditorColorScheme.LINE_NUMBER_CURRENT, text)
    setColor(EditorColorScheme.LINE_DIVIDER, gutter)
    setColor(EditorColorScheme.CURRENT_LINE, gutter)
    setColor(EditorColorScheme.SELECTION_INSERT, accent)
    setColor(EditorColorScheme.SELECTION_HANDLE, accent)
    setColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND, chosen)
    setColor(EditorColorScheme.MATCHED_TEXT_BACKGROUND, chosen)
}

@Composable
private fun FindBar(editor: CodeEditor?, canReplace: Boolean, close: () -> Unit) {
    var find by remember { mutableStateOf("") }
    var with by remember { mutableStateOf("") }
    val s = editor?.searcher
    LaunchedEffect(find) { if (find.isEmpty()) s?.stopSearch() else s?.search(find, EditorSearcher.SearchOptions(true, false)) }
    // The editor refuses these until its search has finished.
    fun act(block: EditorSearcher.() -> Unit) { if (s != null && s.hasQuery()) runCatching { s.block() } }
    Column(Modifier.padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(find, { find = it }, Modifier.weight(1f), label = { Text("Find") }, singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { act { gotoNext() } }))
            IconButton({ act { gotoPrevious() } }) { Icon(Icons.Default.KeyboardArrowUp, "Previous") }
            IconButton({ act { gotoNext() } }) { Icon(Icons.Default.KeyboardArrowDown, "Next") }
            IconButton(close) { Icon(Icons.Default.Close, "Close search") }
        }
        if (canReplace) Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(with, { with = it }, Modifier.weight(1f), label = { Text("Replace with") }, singleLine = true)
            TextButton({ act { if (isMatchedPositionSelected) replaceCurrentMatch(with) else gotoNext() } }) { Text("Replace") }
            TextButton({ act { replaceAll(with) } }) { Text("All") }
        }
    }
}
