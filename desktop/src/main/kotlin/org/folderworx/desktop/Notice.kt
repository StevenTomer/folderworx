package org.folderworx.desktop

import org.folderworx.desktop.dbus.Notifications
import org.freedesktop.dbus.types.UInt32

/** A message on the desktop, for what matters while another program is in front. */
object Notice {
    fun show(title: String, text: String) {
        runCatching {
            sessionBus().use { c ->
                // Some desktops read the text as markup.
                val plain = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                c.getRemoteObject("org.freedesktop.Notifications", "/org/freedesktop/Notifications", Notifications::class.java).Notify("FolderWorX", UInt32(0), "folderworx", title, plain, emptyList(), emptyMap(), -1)
            }
        }
    }
}
