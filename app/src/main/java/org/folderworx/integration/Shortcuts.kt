package org.folderworx.integration

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import org.folderworx.R
import org.folderworx.ui.MainActivity
import org.folderworx.vfs.Location

/** Puts a folder on the home screen. False if the launcher can't do that. */
fun pinFolder(context: Context, l: Location, name: String): Boolean {
    if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) return false
    val open = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(MainActivity.PLACE, l.toString())
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val info = ShortcutInfoCompat.Builder(context, l.toString()).setShortLabel(name)
        .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher)).setIntent(open).build()
    return ShortcutManagerCompat.requestPinShortcut(context, info, null)
}
