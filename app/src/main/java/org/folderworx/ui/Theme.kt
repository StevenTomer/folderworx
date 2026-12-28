package org.folderworx.ui

import android.os.Build
import android.text.format.DateUtils
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import org.folderworx.data.Prefs
import org.folderworx.data.ThemeChoice
import org.folderworx.vfs.FileKind
import java.text.DateFormat
import java.util.Date

private val light = lightColorScheme(
    primary = Color(0xFF1F5FA8), onPrimary = Color.White, primaryContainer = Color(0xFFD5E3FF), onPrimaryContainer = Color(0xFF001B3C),
    secondary = Color(0xFF545F71), secondaryContainer = Color(0xFFD8E3F8), onSecondaryContainer = Color(0xFF111C2B),
    background = Color(0xFFFBFCFF), surface = Color(0xFFFBFCFF), onSurface = Color(0xFF1A1C1E), onSurfaceVariant = Color(0xFF50565F),
    surfaceContainerLow = Color(0xFFF3F5FA), surfaceContainer = Color(0xFFEDF0F6), surfaceContainerHigh = Color(0xFFE6EAF1),
    surfaceContainerHighest = Color(0xFFDFE4EC), outlineVariant = Color(0xFFD3D8E0),
)
private val dark = darkColorScheme(
    primary = Color(0xFFA7C8FF), onPrimary = Color(0xFF003061), primaryContainer = Color(0xFF1B4576), onPrimaryContainer = Color(0xFFD5E3FF),
    secondary = Color(0xFFBCC7DC), secondaryContainer = Color(0xFF34435A), onSecondaryContainer = Color(0xFFD8E3F8),
    background = Color(0xFF111317), surface = Color(0xFF111317), onSurface = Color(0xFFE3E5EA), onSurfaceVariant = Color(0xFFB5BBC6),
    surfaceContainerLow = Color(0xFF181B20), surfaceContainer = Color(0xFF1D2026), surfaceContainerHigh = Color(0xFF262A31),
    surfaceContainerHighest = Color(0xFF30353D), outlineVariant = Color(0xFF3A3F48),
)

@Composable
fun isDark(prefs: Prefs) = when (prefs.theme) {
    ThemeChoice.SYSTEM -> isSystemInDarkTheme()
    ThemeChoice.LIGHT -> false
    ThemeChoice.DARK -> true
}

@Composable
fun FolderWorXTheme(prefs: Prefs, content: @Composable () -> Unit) {
    val dark = isDark(prefs)
    val context = LocalContext.current
    val scheme = when {
        prefs.dynamicColor && Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> org.folderworx.ui.dark
        else -> light
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

/** One steady color per kind of file, readable on light and dark. */
fun kindColor(kind: FileKind, dark: Boolean): Color = when (kind) {
    FileKind.FOLDER -> if (dark) Color(0xFFF2C063) else Color(0xFFD99A1C)
    FileKind.DOCUMENT -> if (dark) Color(0xFFFF9A8F) else Color(0xFFC4402F)
    FileKind.IMAGE -> if (dark) Color(0xFF7FD6A8) else Color(0xFF1F8A55)
    FileKind.VIDEO -> if (dark) Color(0xFFD3A6FF) else Color(0xFF7E3FC2)
    FileKind.AUDIO -> if (dark) Color(0xFFFFA9D2) else Color(0xFFB83279)
    FileKind.ARCHIVE -> if (dark) Color(0xFFD6B99A) else Color(0xFF7D5A34)
    FileKind.APK -> if (dark) Color(0xFFA9D672) else Color(0xFF4E8016)
    FileKind.TEXT -> if (dark) Color(0xFF9CC4F5) else Color(0xFF2D6CB5)
    FileKind.OTHER -> if (dark) Color(0xFFB0B6C0) else Color(0xFF656C77)
}

fun formatSize(bytes: Long): String = when {
    bytes < 0 -> "?"
    bytes >= 1_000_000_000_000 -> "%.2f TB".format(bytes / 1e12)
    bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
    bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1e6)
    bytes >= 1_000 -> "%d KB".format(bytes / 1000)
    else -> "$bytes B"
}

/** The time for today, otherwise the date, in the phone's own format. */
fun formatDate(time: Long): String = when {
    time <= 0 -> ""
    DateUtils.isToday(time) -> DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(time))
    else -> DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(time))
}

fun formatFullDate(time: Long): String =
    if (time <= 0) "Unknown" else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date(time))

fun items(n: Int) = if (n == 1) "1 item" else "$n items"
