package org.folderworx.ui

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import org.folderworx.AndroidGraph
import kotlinx.coroutines.launch
import org.folderworx.FolderWorX
import org.folderworx.archive.ArchiveFileSystem
import org.folderworx.data.AndroidVolumes
import org.folderworx.integration.FileProvider
import org.folderworx.vfs.ContentFileSystem
import org.folderworx.vfs.Location

class SavedBrowserModel(graph: AndroidGraph, private val state: SavedStateHandle) : BrowserModel(graph) {
    /** Android may close the app while another one is on screen. Coming back should not lose the place. */
    fun start(mode: Mode, place: Location?) {
        val before = state.get<Bundle>("place")?.getStringArrayList("trail")
        begin(mode, place, before)
        if (mode is Mode.Browse) state.setSavedStateProvider("place") { Bundle().apply { putStringArrayList("trail", ArrayList(trail())) } }
    }
}

abstract class BrowserActivity : ComponentActivity() {
    protected val model: SavedBrowserModel by viewModels {
        viewModelFactory { initializer { SavedBrowserModel((this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as FolderWorX).graph, createSavedStateHandle()) } }
    }
    protected abstract fun mode(): Mode?
    protected open fun startAt(): Location? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = mode()
        if (mode == null) {
            finish()
            return
        }
        val graph = (application as FolderWorX).graph
        setContent {
            // Nothing is drawn until the settings are read, which takes a few milliseconds.
            val prefs = graph.prefs.collectAsStateWithLifecycle().value ?: return@setContent
            val dark = isDark(graph.platform, prefs)
            LaunchedEffect(dark) {
                val style = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                enableEdgeToEdge(style, style)
            }
            var access by remember { mutableStateOf(AndroidVolumes.hasAccess()) }
            LifecycleResumeEffect(Unit) { access = AndroidVolumes.hasAccess(); onPauseOrDispose { } }
            FolderWorXTheme(graph.platform, prefs) {
                if (!access || !prefs.welcomeDone) {
                    PermissionsScreen { access = AndroidVolumes.hasAccess(); graph.scope.launch { graph.settings.setWelcomeDone() } }
                } else {
                    remember { model.start(mode, startAt()); true }
                    // Sharing that was switched on goes on, also after a restart.
                    LaunchedEffect(Unit) { graph.links.refresh() }
                    BrowserScreen(model, prefs, remember { AndroidShell(this@BrowserActivity, graph) })
                }
            }
        }
    }
}

class MainActivity : BrowserActivity() {
    override fun mode() = Mode.Browse
    override fun startAt() = place(intent)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        place(intent)?.let { model.begin(Mode.Browse, it) }
    }

    /** The folder another app, or a shortcut, wants to see. An archive counts as one. */
    private fun place(i: Intent): Location? {
        i.getStringExtra(PLACE)?.let { return Location.parse(it) }
        if (i.action != Intent.ACTION_VIEW) return null
        val uri = i.data ?: return null
        if (uri.scheme == "file") return uri.path?.let { Location.local(it) }
        if (uri.scheme != "content") return null
        // Folders are handed over as "volume:path" by Android's own storage provider.
        if (uri.authority == "com.android.externalstorage.documents") {
            val id = runCatching { android.provider.DocumentsContract.getDocumentId(uri) }.getOrNull()
                ?: runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            val path = id?.let { if (it.startsWith("primary:")) AndroidVolumes.internal.path + "/" + it.substringAfter(':') else "/storage/" + it.replaceFirst(':', '/') }
            if (path != null) return Location.local(path).let { if (java.io.File(it.path).isDirectory) it else ArchiveFileSystem.root(it) }
        }
        return ArchiveFileSystem.root(ContentFileSystem.location(this, uri))
    }

    companion object {
        const val PLACE = "org.folderworx.PLACE"
    }
}

/** Choosing files for another app, or a folder for files another app shared. */
class PickActivity : BrowserActivity() {
    /** What another app wants saved. */
    private var uris: List<Uri> = emptyList()

    override fun mode(): Mode? = when (intent.action) {
        Intent.ACTION_GET_CONTENT -> {
            val types = intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList()?.ifEmpty { null } ?: listOf(intent.type ?: "*/*")
            Mode.Pick(types, intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        }
        Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { uris = listOf(it); Mode.SaveHere(1) }
        Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { uris = it; Mode.SaveHere(it.size) }
        else -> null
    }

    fun deliver(files: List<Location>) {
        // A picked file from a server or an archive is streamed when the other app reads it.
        val uris = files.map(FileProvider::uriFor)
        val result = Intent().addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (uris.size == 1) result.data = uris[0]
        result.clipData = ClipData(null, arrayOf("*/*"), ClipData.Item(uris[0])).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        setResult(Activity.RESULT_OK, result)
        finish()
    }

    fun save(to: Location) {
        val from = uris
        if (from.isNotEmpty()) model.import(to) { from.map { ContentFileSystem.location(applicationContext, it) } }
        finish()
    }
}
