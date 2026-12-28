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
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.folderworx.FolderWorX
import org.folderworx.archive.ArchiveFileSystem
import org.folderworx.data.Volumes
import org.folderworx.integration.FileProvider
import org.folderworx.vfs.ContentFileSystem
import org.folderworx.vfs.Location

abstract class BrowserActivity : ComponentActivity() {
    protected val model: BrowserModel by viewModels()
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
            val dark = isDark(prefs)
            LaunchedEffect(dark) {
                val style = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                enableEdgeToEdge(style, style)
            }
            var access by remember { mutableStateOf(Volumes.hasAccess()) }
            LifecycleResumeEffect(Unit) { access = Volumes.hasAccess(); onPauseOrDispose { } }
            FolderWorXTheme(prefs) {
                if (!access || !prefs.welcomeDone) {
                    PermissionsScreen { access = Volumes.hasAccess(); graph.scope.launch { graph.settings.setWelcomeDone() } }
                } else {
                    remember { model.begin(mode, startAt()); true }
                    // Sharing that was switched on goes on, also after a restart.
                    LaunchedEffect(Unit) { graph.links.refresh() }
                    BrowserScreen(model, prefs)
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
            val path = id?.let { if (it.startsWith("primary:")) Volumes.internal.path + "/" + it.substringAfter(':') else "/storage/" + it.replaceFirst(':', '/') }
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
    override fun mode(): Mode? = when (intent.action) {
        Intent.ACTION_GET_CONTENT -> {
            val types = intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList()?.ifEmpty { null } ?: listOf(intent.type ?: "*/*")
            Mode.Pick(types, intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        }
        Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { Mode.SaveHere(listOf(it)) }
        Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { Mode.SaveHere(it) }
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
        (mode() as? Mode.SaveHere)?.let { model.import(it.uris, to) }
        finish()
    }
}
