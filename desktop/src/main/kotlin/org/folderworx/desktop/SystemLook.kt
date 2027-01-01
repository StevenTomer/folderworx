package org.folderworx.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.folderworx.desktop.dbus.PortalSettings
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.types.Variant
import java.io.File
import java.util.concurrent.TimeUnit

/** Whether the desktop is light or dark. */
object SystemLook {
    var dark by mutableStateOf(false); private set

    /** Asked again whenever the window comes to the front. Away from the screen's thread. */
    fun refresh() { dark = portal() ?: kde() ?: gnome() ?: false }

    private fun portal(): Boolean? = runCatching {
        DBusConnectionBuilder.forSessionBus().withShared(false).build().use { c ->
            var v: Any? = c.getRemoteObject("org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop", PortalSettings::class.java).Read("org.freedesktop.appearance", "color-scheme")
            while (v is Variant<*>) v = v.value
            when ((v as? Number)?.toInt()) { 1 -> true; 2 -> false; else -> null }
        }
    }.getOrNull()

    /** Dark if the window background is. */
    private fun kde(): Boolean? = runCatching {
        var part = ""
        File(Folders.configHome, "kdeglobals").readLines().firstNotNullOfOrNull { l ->
            if (l.startsWith("[")) part = l
            if (part == "[Colors:Window]" && l.startsWith("BackgroundNormal=")) l.substringAfter('=').split(',').sumOf { it.trim().toInt() } < 384 else null
        }
    }.getOrNull()

    private fun gnome(): Boolean? = runCatching {
        val p = ProcessBuilder("gsettings", "get", "org.gnome.desktop.interface", "color-scheme").redirectErrorStream(true).start()
        if (!p.waitFor(2, TimeUnit.SECONDS)) { p.destroy(); return null }
        "dark" in p.inputStream.readBytes().decodeToString()
    }.getOrNull()
}
