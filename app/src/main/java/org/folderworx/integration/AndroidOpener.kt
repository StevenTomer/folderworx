package org.folderworx.integration

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import org.folderworx.ui.AppChoice
import org.folderworx.ui.Opener
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Vfs

/** Hands files to other apps. */
class AndroidOpener(private val context: Context, private val vfs: Vfs) : Opener {
    private val packages get() = context.packageManager

    fun viewIntent(e: Entry, type: String = Mime.of(e.location.name)): Intent {
        val uri = FileProvider.uriFor(e.location)
        // Write access too, so an editor can save back to the same place.
        val write = if (vfs[e.location].writable) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or write)
    }

    private fun find(intent: Intent) = packages.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        .filter { it.activityInfo.packageName != context.packageName && it.activityInfo.exported }

    override fun choices(e: Entry, anyType: Boolean): List<AppChoice> {
        val found = if (anyType) {
            listOf("text/plain", "image/*", "video/*", "audio/*", "application/pdf", "application/zip", "*/*")
                .flatMap { find(viewIntent(e, it)) }
        } else find(viewIntent(e))
        return found.distinctBy { it.activityInfo.packageName + it.activityInfo.name }
            .map { AppChoice(ComponentName(it.activityInfo.packageName, it.activityInfo.name).flattenToString(), it.loadLabel(packages).toString(), it.loadIcon(packages).toBitmap(96, 96).asImageBitmap()) }
            .sortedBy { it.label.lowercase() }
    }

    /** The app Android itself would use without asking, if there is one. */
    override fun systemDefault(e: Entry): String? = packages.resolveActivity(viewIntent(e), PackageManager.MATCH_DEFAULT_ONLY)
        ?.activityInfo?.takeIf { it.packageName != "android" && it.packageName != context.packageName && "resolver" !in it.name.lowercase() }
        ?.let { ComponentName(it.packageName, it.name).flattenToString() }

    /** False when that app is gone or refuses. */
    fun open(activity: Activity, e: Entry, app: String): Boolean {
        val intent = viewIntent(e).setComponent(ComponentName.unflattenFromString(app) ?: return false)
        return try {
            activity.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun share(activity: Activity, entries: List<Entry>) {
        val uris = ArrayList(entries.map { FileProvider.uriFor(it.location) })
        val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        intent.type = Mime.common(entries.map { Mime.of(it.location.name) })
        intent.clipData = ClipData(null, arrayOf(intent.type), ClipData.Item(uris[0])).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        activity.startActivity(Intent.createChooser(intent, null))
    }
}
