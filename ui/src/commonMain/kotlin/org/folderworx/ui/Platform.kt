package org.folderworx.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import kotlinx.coroutines.flow.Flow
import org.folderworx.net.Found
import org.folderworx.net.Server
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location

val LocalPlatform = staticCompositionLocalOf<Platform> { error("no platform") }

/** Whether something is allowed, and how to ask for it. */
class Permission(val allowed: Boolean, val ask: () -> Unit)

/** What the screens need from the system they run on. */
interface Platform {
    /** "Android", for messages. */
    val name: String
    val version: String
    val deviceIcon: ImageVector
    /** Title above the disks. */
    val deviceTitle: String get() = "Device"
    /** Why some folders can't be read here. */
    val unreadable: String
    /** What only this version of the app is built on. */
    val libraries: List<Library>

    /** Whether texts open in this app itself. */
    val hasTextEditor: Boolean get() = true

    /** Whether the network still works while another app is in front. */
    val networkWhileHidden: Boolean get() = false

    /** "tap" or "click", for messages. */
    val tap: String get() = "tap"
    /** Files are mostly clicked, not touched: one click selects, two open, and the right button shows a menu. */
    val hasMouse: Boolean get() = false
    val canShare: Boolean get() = true
    @Composable fun isDark(): Boolean = androidx.compose.foundation.isSystemInDarkTheme()

    val hasWallpaperColors: Boolean
    @Composable fun wallpaperColors(dark: Boolean): ColorScheme

    /** The system's way to go back. The one added last goes first. */
    @Composable fun BackHandler(enabled: Boolean, back: () -> Unit)

    fun clip(text: String): ClipEntry

    /** Calls back when something in a folder changes. Returns what ends it. */
    fun watch(path: String, changed: () -> Unit): () -> Unit

    /** Lets a person choose a small file. Gives no more than [limit] bytes, and none if it can't be read. */
    @Composable fun filePicker(limit: Int, picked: (ByteArray) -> Unit): () -> Unit

    /** Whether devices on the same network can be reached. */
    @Composable fun localNetwork(answered: () -> Unit): Permission
    /** Servers nearby. A null says that every address has been tried. */
    fun discover(): Flow<Found?>

    /** Drives that the system only hands out one at a time. */
    fun drives(): List<Location>
    fun driveName(l: Location): String
    fun forgetDrive(l: Location)
    /** Null if that isn't needed here. Gives null for what isn't a drive. */
    @Composable fun drivePicker(picked: (Location?) -> Unit): (() -> Unit)?

    val canPin: Boolean
    /** Puts a folder on the home screen. False if that isn't possible. */
    fun pin(l: Location, name: String): Boolean

    /** What starts dragging files out of the list. */
    @Composable fun dragStarter(): (List<Entry>) -> Unit
    /** Files dragged from this app, or null if they come from another. */
    fun dragged(event: DragAndDropEvent): DraggedFiles?

    /** Lets the mouse drag files out of the list. */
    fun dragSource(files: () -> List<Entry>): Modifier = Modifier

    /** Lets other programs paste these files, too. */
    fun offer(files: Clipboard?) {}
    /** Files that another program has copied. */
    fun offered(): Clipboard? = null

    /** Finds another device and connects to it. */
    @Composable fun DeviceDialog(model: BrowserModel, close: () -> Unit)
}

@Composable
fun BackHandler(enabled: Boolean = true, back: () -> Unit) = LocalPlatform.current.BackHandler(enabled, back)

/** One window, and what can be done from it. */
interface Shell {
    /** Only asked for where there is a built-in editor. */
    fun openText(l: Location) {}
    /** Opens a file with the app called [app]. False when that app is gone or refuses. */
    fun open(e: Entry, app: String): Boolean
    fun share(entries: List<Entry>)
    /** Files dropped here by another app, or null if there are none. Called away from the screen's thread. */
    fun accept(event: DragAndDropEvent): (() -> List<Location>)?

    /** Ends the window. Like the next two, only used while it serves another app. */
    fun finish()
    fun deliver(files: List<Location>)
    fun save(to: Location)
}

class AppChoice(val id: String, val label: String, val icon: ImageBitmap?)

/** The other apps on this device. */
interface Opener {
    /** Those that say they can open a file, or with [anyType], all that open any file. */
    fun choices(e: Entry, anyType: Boolean = false): List<AppChoice>
    /** The app the system itself would use without asking, if there is one. */
    fun systemDefault(e: Entry): String?

    /** Programs for typing commands. Null where there is nothing like that. */
    fun terminals(): List<AppChoice>? = null
    /** Starts one of them in a folder. False when it is gone or does not start. */
    fun openTerminal(app: String, path: String) = false
    /** The same on an SFTP server, through SSH, which asks for the password itself. Without a [path] it begins where the server wants. */
    fun openSsh(app: String, server: Server, path: String?) = false
    val hasSsh: Boolean get() = false
}

/** Small pictures of files. */
interface Thumbnails {
    fun possible(e: Entry): Boolean
    fun cached(e: Entry, px: Int): ImageBitmap?
    suspend fun load(e: Entry, px: Int): ImageBitmap?
}
