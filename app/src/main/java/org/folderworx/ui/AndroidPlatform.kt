package org.folderworx.ui

import android.Manifest
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import org.folderworx.BuildConfig
import org.folderworx.data.FolderWatch
import org.folderworx.integration.pinFolder
import org.folderworx.net.discover
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location

/** From Android 17 on, reaching a computer on the same network needs the person's consent. */
fun Context.canUseLocalNetwork() =
    Build.VERSION.SDK_INT < 37 || granted(Manifest.permission.ACCESS_LOCAL_NETWORK)

class AndroidPlatform(private val context: Context) : Platform {
    override val name get() = "Android"
    override val version: String get() = BuildConfig.VERSION_NAME
    override val deviceIcon get() = Icons.Default.PhoneAndroid
    override val unreadable get() = "Android keeps the data of other apps to itself."
    override val libraries = listOf(
        Library("libarchive for Android", "Reads archives", "Apache-2.0, libarchive: BSD", "https://github.com/zhanghai/libarchive-android"),
        Library("sora-editor", "Text editor, © Rosemoe", "LGPL-2.1", "https://github.com/Rosemoe/sora-editor"),
    )

    override val hasWallpaperColors get() = Build.VERSION.SDK_INT >= 31
    @RequiresApi(31)
    @Composable override fun wallpaperColors(dark: Boolean) = LocalContext.current.let { if (dark) dynamicDarkColorScheme(it) else dynamicLightColorScheme(it) }

    @Composable override fun BackHandler(enabled: Boolean, back: () -> Unit) = androidx.activity.compose.BackHandler(enabled, back)

    override fun clip(text: String) = ClipEntry(ClipData.newPlainText("FolderWorX", text))
    override fun watch(path: String, changed: () -> Unit) = FolderWatch.start(path, changed)

    @Composable override fun filePicker(limit: Int, picked: (ByteArray) -> Unit): () -> Unit {
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) picked(runCatching { context.contentResolver.openInputStream(uri)!!.use { it.readAtMost(limit) } }.getOrDefault(ByteArray(0)))
        }
        return { pick.launch(arrayOf("*/*")) }
    }

    @Composable override fun localNetwork(answered: () -> Unit): Permission {
        // Counting the answers makes whoever shows this look again.
        var answers by remember { mutableIntStateOf(0) }
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { answers++; answered() }
        return Permission(answers >= 0 && context.canUseLocalNetwork()) { ask.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }
    }

    override fun discover() = discover(context)

    override fun drives() = context.contentResolver.persistedUriPermissions.map { Location(Location.SAF, it.uri.toString(), "/") }

    override fun driveName(l: Location): String {
        val id = runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(l.authority)) }.getOrNull() ?: return "USB drive"
        val folder = id.substringAfter(':').substringAfterLast('/')
        if (folder.isNotEmpty()) return folder
        val uuid = id.substringBefore(':')
        return context.getSystemService(StorageManager::class.java).storageVolumes.find { it.uuid == uuid }?.getDescription(context) ?: "USB drive"
    }

    private val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    override fun forgetDrive(l: Location) { runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(l.authority), access) } }

    @Composable override fun drivePicker(picked: (Location?) -> Unit): () -> Unit {
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            if (uri.authority != "com.android.externalstorage.documents") return@rememberLauncherForActivityResult picked(null)
            context.contentResolver.takePersistableUriPermission(uri, access)
            picked(Location(Location.SAF, uri.toString(), "/"))
        }
        return { pick.launch(null) }
    }

    override val canPin get() = true
    override fun pin(l: Location, name: String) = pinFolder(context, l, name)

    @Composable override fun dragStarter(): (List<Entry>) -> Unit {
        val view = LocalView.current
        return { startDrag(view, it) }
    }

    override fun dragged(event: DragAndDropEvent) = event.toAndroidDragEvent().localState as? DraggedFiles

    @Composable override fun DeviceDialog(model: BrowserModel, close: () -> Unit) = AndroidDeviceDialog(model, close)
}
