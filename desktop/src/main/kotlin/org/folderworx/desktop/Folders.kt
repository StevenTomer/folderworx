package org.folderworx.desktop

import org.folderworx.vfs.Location
import java.io.File

/** Where things belong: on Linux as the XDG base directory rules say, on Windows in the two folders for programs' data. */
object Folders {
    val home: String = System.getProperty("user.home")
    private fun xdg(name: String, otherwise: String) = File(System.getenv(name)?.takeIf { it.startsWith("/") } ?: "$home/$otherwise")
    val configHome = xdg("XDG_CONFIG_HOME", ".config")
    val dataHome = xdg("XDG_DATA_HOME", ".local/share")
    val cacheHome = xdg("XDG_CACHE_HOME", ".cache")
    private fun appData(name: String, otherwise: String) = File(System.getenv(name)?.ifBlank { null } ?: "$home\\AppData\\$otherwise", "FolderWorX")
    val config = if (Location.isWindows) appData("APPDATA", "Roaming") else File(configHome, "folderworx")
    val data = if (Location.isWindows) appData("LOCALAPPDATA", "Local") else File(dataHome, "folderworx")
    val cache = if (Location.isWindows) File(data, "Cache") else File(cacheHome, "folderworx")

    /** Where programs and file types are described. The first one wins. */
    val shared: List<File> = (
        listOf(dataHome, File(dataHome, "flatpak/exports/share")) +
            (System.getenv("XDG_DATA_DIRS")?.ifBlank { null } ?: "/usr/local/share:/usr/share").split(':').filter { it.startsWith("/") }.map(::File) +
            listOf(File("/usr/local/share"), File("/usr/share"), File("/var/lib/flatpak/exports/share"), File("/var/lib/snapd/desktop"))
        ).distinct().filter { it.isDirectory }

    /** Downloads, Documents and so on, under the names they have in the person's language. */
    val own: List<Location> get() = Pc.here.own
}

/** For files that only this person may read. */
fun File.makePrivateFolder() = apply {
    mkdirs()
    runCatching { java.nio.file.Files.setPosixFilePermissions(toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")) }
}
