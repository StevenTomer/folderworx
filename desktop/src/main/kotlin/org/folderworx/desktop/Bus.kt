package org.folderworx.desktop

import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.exceptions.DBusException
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.Variant
import java.io.IOException

/** The system's message bus, through which Linux programs ask for Bluetooth and networks. Connected when first needed, and again if lost. */
internal class Bus {
    private var open: DBusConnection? = null
    @get:Synchronized
    val now: DBusConnection get() = open?.takeIf { it.isConnected } ?: try {
        connect(DBusConnectionBuilder.forSystemBus()).also { open = it }
    } catch (e: DBusException) {
        throw IOException("The system’s message bus can’t be reached.", e)
    }

    fun get(service: String, path: String, type: String, name: String): Any? = plain(now.getRemoteObject(service, path, Properties::class.java).Get<Any?>(type, name))
    fun set(service: String, path: String, type: String, name: String, value: Any) = now.getRemoteObject(service, path, Properties::class.java).Set(type, name, value)
}

internal fun plain(v: Any?): Any? = if (v is Variant<*>) plain(v.value) else v
internal fun words(e: Throwable) = (e.message ?: e.javaClass.simpleName).take(200)

/** Without a bus, the library would otherwise go on trying for many seconds. */
private fun connect(b: DBusConnectionBuilder): DBusConnection = b.withShared(false).transportConfig().withTimeout(1000).back().build()
/** The bus of this person's desktop. */
internal fun sessionBus(): DBusConnection = connect(DBusConnectionBuilder.forSessionBus())

/** The names of all programs on this bus. The connection's own "names" are only those of this app. */
internal fun DBusConnection.running(): Set<String> = ask().ListNames().toSet()
/** The names of those that start when somebody asks for them. */
internal fun DBusConnection.startable(): Set<String> = ask().ListActivatableNames().toSet()
private fun DBusConnection.ask() = getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", org.freedesktop.dbus.interfaces.DBus::class.java)
