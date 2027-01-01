package org.folderworx.desktop

import org.folderworx.desktop.dbus.NetworkManager
import org.folderworx.desktop.dbus.NetworkSettings
import org.folderworx.desktop.dbus.SavedConnection
import org.folderworx.link.PrivateWifi
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.util.UUID

/**
 * Joins the private network that a phone opens, as any computer joins a Wi-Fi network, through NetworkManager.
 * The network is never saved, only kept in memory.
 */
class LinuxWifi(
    /** May it leave the network called this, for the device called that? */
    private val ask: (network: String, device: String) -> Boolean,
) : PrivateWifi {
    private val bus = Bus()
    private var before: DBusPath? = null
    private var mine: DBusPath? = null
    @Volatile override var isUp = false; private set

    private val manager get() = bus.now.getRemoteObject(NM, ROOT, NetworkManager::class.java)
    private fun device(): String? = manager.GetDevices().map { it.path }.firstOrNull { (bus.get(NM, it, "$NM.Device", "DeviceType") as? Number)?.toInt() == 2 && (bus.get(NM, it, "$NM.Device", "State") as Number).toInt() > 20 }
    private fun active(device: String): DBusPath? = (bus.get(NM, device, "$NM.Device", "ActiveConnection") as? DBusPath)?.takeIf { it.path != "/" }

    override val isAllowed get() = runCatching { bus.get(NM, ROOT, NM, "WirelessEnabled") == true && device() != null }.getOrDefault(false)

    override fun mayStart(device: String): Boolean = runCatching {
        val current = active(device()!!) ?: return true
        ask(bus.get(NM, current.path, "$NM.Connection.Active", "Id").toString(), device)
    }.getOrDefault(false)

    /** Phones can do that, and their network is the one that both use. */
    override fun open(): PrivateWifi.Group? = null

    @Synchronized
    override fun join(name: String, password: String): Boolean = try {
        connect(name, password)
        isUp = true
        true
    } catch (_: Exception) {
        leave()
        false
    }

    private fun connect(name: String, password: String) {
        val device = device()!!
        before = active(device)?.let { bus.get(NM, it.path, "$NM.Connection.Active", "Connection") as? DBusPath }
        val settings = mapOf<String, Map<String, Variant<*>>>(
            "connection" to mapOf("id" to Variant(ID), "uuid" to Variant(UUID.randomUUID().toString()), "type" to Variant("802-11-wireless"), "autoconnect" to Variant(false)),
            // Saving power makes the computer miss what the phone sends, and the phone slow down.
            "802-11-wireless" to mapOf("ssid" to Variant(name.toByteArray(), "ay"), "mode" to Variant("infrastructure"), "powersave" to Variant(UInt32(2))),
            "802-11-wireless-security" to mapOf("key-mgmt" to Variant("wpa-psk"), "psk" to Variant(password)),
            // Only for the phone: everything else keeps its way out, if there is another.
            "ipv4" to mapOf("method" to Variant("auto"), "never-default" to Variant(true)),
            "ipv6" to mapOf("method" to Variant("disabled")),
        )
        mine = bus.now.getRemoteObject(NM, "$ROOT/Settings", NetworkSettings::class.java).AddConnectionUnsaved(settings)
        // A network that has only just been opened may not have been seen yet.
        repeat(3) {
            val a = try { manager.ActivateConnection(mine!!, DBusPath(device), DBusPath("/")) } catch (_: DBusExecutionException) { Thread.sleep(3000); return@repeat }
            val end = System.nanoTime() + 40_000_000_000
            while (System.nanoTime() < end) {
                val state = runCatching { (bus.get(NM, a.path, "$NM.Connection.Active", "State") as Number).toInt() }.getOrDefault(4)
                if (state == 2) return
                if (state >= 3) break
                Thread.sleep(300)
            }
            Thread.sleep(1500)
        }
        error("Not joined")
    }

    @Synchronized
    override fun leave() {
        isUp = false
        val m = mine ?: return
        mine = null
        runCatching { bus.now.getRemoteObject(NM, m.path, SavedConnection::class.java).Delete() }
        val b = before ?: return
        before = null
        runCatching { manager.ActivateConnection(b, DBusPath(device()!!), DBusPath("/")) }
    }

    /** If the app was ended while on such a network, this goes back to the earlier one. */
    fun cleanUp() {
        runCatching {
            val all = bus.now.getRemoteObject(NM, "$ROOT/Settings", NetworkSettings::class.java).ListConnections()
            for (p in all) runCatching {
                val s = bus.now.getRemoteObject(NM, p.path, SavedConnection::class.java)
                if (plain(s.GetSettings()["connection"]?.get("id")) == ID) s.Delete()
            }
        }
    }

    private companion object { const val NM = "org.freedesktop.NetworkManager"; const val ROOT = "/org/freedesktop/NetworkManager"; const val ID = "FolderWorX private network" }
}
