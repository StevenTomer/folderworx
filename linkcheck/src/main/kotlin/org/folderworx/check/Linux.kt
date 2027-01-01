package org.folderworx.check

import com.sun.jna.LastErrorException
import com.sun.jna.Library
import com.sun.jna.Native
import org.folderworx.check.dbus.Adapter
import org.folderworx.check.dbus.BluezDevice
import org.folderworx.check.dbus.NetworkManager
import org.folderworx.check.dbus.NetworkSettings
import org.folderworx.check.dbus.Profile
import org.folderworx.check.dbus.ProfileManager
import org.folderworx.check.dbus.SavedConnection
import org.folderworx.link.StreamSocket
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.FileDescriptor
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.exceptions.DBusException
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.ObjectManager
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@Suppress("FunctionName")
private interface C : Library {
    @Throws(LastErrorException::class) fun socket(domain: Int, type: Int, protocol: Int): Int
    @Throws(LastErrorException::class) fun connect(fd: Int, address: ByteArray, size: Int): Int
    @Throws(LastErrorException::class) fun read(fd: Int, b: ByteArray, n: Long): Long
    @Throws(LastErrorException::class) fun write(fd: Int, b: ByteArray, n: Long): Long
    @Throws(LastErrorException::class) fun dup(fd: Int): Int
    @Throws(LastErrorException::class) fun fcntl(fd: Int, command: Int, vararg more: Any): Int
    fun shutdown(fd: Int, how: Int): Int
    fun close(fd: Int): Int
}

private val c: C by lazy { Native.load("c", C::class.java) }

private const val INTERRUPTED = 4

/** For finding faults: set FWX_TRACE=1. */
private fun trace(what: Any) { if (System.getenv("FWX_TRACE") != null) { if (what is Throwable) what.printStackTrace() else System.err.println(what) } }

/** A connected Bluetooth socket as Java streams. */
private fun streams(fd: Int): Socket {
    // BlueZ hands over sockets that don't wait.
    c.fcntl(fd, 4, c.fcntl(fd, 3) and 0x800.inv())
    val input = object : InputStream() {
        override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val t = ByteArray(minOf(len, 16384))
            while (true) try {
                val n = c.read(fd, t, t.size.toLong()).toInt()
                if (n <= 0) { trace("end of input"); return -1 }
                t.copyInto(b, off, 0, n)
                return n
            } catch (e: LastErrorException) { if (e.errorCode != INTERRUPTED) throw IOException("The Bluetooth connection ended (${e.errorCode}).").also { trace(it) } }
        }
    }
    val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            var at = off
            while (at < off + len) try {
                val t = b.copyOfRange(at, minOf(off + len, at + 16384))
                at += c.write(fd, t, t.size.toLong()).toInt()
            } catch (e: LastErrorException) { if (e.errorCode != INTERRUPTED) throw IOException("The Bluetooth connection ended (${e.errorCode}).").also { trace(it) } }
        }
    }
    return StreamSocket(input, output) { trace(Throwable("closed here")); c.shutdown(fd, 2); c.close(fd) }
}

private fun systemBus(): DBusConnection = try {
    DBusConnectionBuilder.forSystemBus().withShared(false).build()
} catch (e: DBusException) {
    throw NotPossible("The system's message bus can't be reached.", e)
}

private fun DBusConnection.get(service: String, path: String, type: String, name: String): Any? =
    unwrap(getRemoteObject(service, path, Properties::class.java).Get<Any?>(type, name))

private fun unwrap(v: Any?): Any? = if (v is Variant<*>) unwrap(v.value) else v

private fun DBusConnection.set(service: String, path: String, type: String, name: String, value: Any) =
    getRemoteObject(service, path, Properties::class.java).Set(type, name, value)

private fun words(e: Throwable) = (e.message ?: e.javaClass.simpleName).take(200)

/** Bluetooth through BlueZ, which every Linux desktop uses. */
class LinuxRadio : Radio {
    private val bus by lazy { systemBus() }
    private lateinit var adapter: String
    private val arrivals = LinkedBlockingQueue<Socket>()
    @Volatile private var taker: ((Socket) -> Unit)? = null
    private var registered = false

    private val profile = object : Profile {
        override fun getObjectPath() = PROFILE
        override fun isRemote() = false
        override fun Release() = Unit
        override fun RequestDisconnection(device: DBusPath) = Unit
        override fun NewConnection(device: DBusPath, fd: FileDescriptor, properties: Map<String, Variant<*>>) {
            val s = streams(c.dup(fd.intFileDescriptor))
            val t = taker
            if (t != null) Thread { t(s) }.apply { isDaemon = true }.start() else arrivals.put(s)
        }
    }

    private fun objects() = bus.getRemoteObject(BLUEZ, "/", ObjectManager::class.java).GetManagedObjects()

    override fun check() {
        val all = try { objects() } catch (e: Exception) { throw NotPossible("The Bluetooth service (BlueZ) is not running: ${words(e)}", e) }
        adapter = all.entries.filter { "org.bluez.Adapter1" in it.value }.minOfOrNull { it.key.path } ?: throw NotPossible("This computer has no Bluetooth adapter.")
        if (bus.get(BLUEZ, adapter, "org.bluez.Adapter1", "Powered") != true) throw NotPossible("Bluetooth is switched off.")
        if (!registered) {
            bus.exportObject(PROFILE, profile)
            // As on Android: FolderWorX checks the keys itself, so the system should not ask for a pairing.
            bus.getRemoteObject(BLUEZ, "/org/bluez", ProfileManager::class.java).RegisterProfile(
                DBusPath(PROFILE), SERVICE.toString(),
                mapOf("Name" to Variant("FolderWorX"), "RequireAuthentication" to Variant(false), "RequireAuthorization" to Variant(false), "Channel" to Variant(org.freedesktop.dbus.types.UInt16(22))),
            )
            registered = true
        }
    }

    override fun find(seconds: Int): List<Found> {
        val a = bus.getRemoteObject(BLUEZ, adapter, Adapter::class.java)
        try { a.StartDiscovery(); Thread.sleep(seconds * 1000L) } finally { runCatching { a.StopDiscovery() } }
        return objects().values.mapNotNull { it["org.bluez.Device1"] }.filter { unwrap(it["Adapter"]).let { p -> (p as? DBusPath)?.path == adapter } }
            .filter { d ->
                // Phones, computers, and what doesn't say what it is. Bluetooth LE gadgets have no class.
                val kind = (unwrap(d["Class"]) as? Number)?.toInt()?.let { it shr 8 and 0x1f }
                kind != null && kind in listOf(0, 1, 2, 31) || unwrap(d["Paired"]) == true && kind == null
            }
            .map { Found(unwrap(it["Alias"]).toString(), unwrap(it["Address"]).toString()) }
    }

    override val routes: Map<String, (String) -> Socket> = linkedMapOf("BlueZ" to ::throughBluez, "direct" to ::direct)

    private fun throughBluez(address: String): Socket {
        arrivals.clear()
        val d = bus.getRemoteObject(BLUEZ, "$adapter/dev_${address.replace(':', '_')}", BluezDevice::class.java)
        try { d.ConnectProfile(SERVICE.toString()) } catch (e: DBusExecutionException) { throw IOException("BlueZ: ${words(e)}", e) }
        return arrivals.poll(20, TimeUnit.SECONDS) ?: throw IOException("BlueZ connected, but did not hand over the connection.")
    }

    private fun little(address: String) = address.split(':').reversed().map { it.toInt(16).toByte() }.toByteArray()

    /** Without BlueZ: asks the phone which channel FolderWorX is on, then connects to it. */
    private fun direct(address: String): Socket {
        val channel = channel(address)
        val fd = c.socket(31, 1, 3)
        try { c.connect(fd, byteArrayOf(31, 0) + little(address) + channel.toByte() + 0, 10) } catch (e: LastErrorException) { c.close(fd); throw IOException("The phone did not answer (${e.errorCode}).") }
        return streams(fd)
    }

    private fun channel(address: String): Int {
        val fd = c.socket(31, 5, 0)
        try {
            c.connect(fd, byteArrayOf(31, 0, 1, 0) + little(address) + ByteArray(4), 14)
            val uuid = ByteBuffer.allocate(16).putLong(SERVICE.mostSignificantBits).putLong(SERVICE.leastSignificantBits).array()
            val question = byteArrayOf(0x35, 0x11, 0x1c) + uuid + byteArrayOf(0xff.toByte(), 0xff.toByte(), 0x35, 5, 0x0a, 0, 0, 0xff.toByte(), 0xff.toByte(), 0)
            c.write(fd, byteArrayOf(6, 0, 1, 0, question.size.toByte()) + question, question.size + 5L)
            val b = ByteArray(4096)
            val n = c.read(fd, b, b.size.toLong()).toInt()
            // In the answer: the protocol RFCOMM (UUID 3), followed by its channel.
            for (i in 0 until n - 4) if (b[i] == 0x19.toByte() && b[i + 1] == 0.toByte() && b[i + 2] == 3.toByte() && b[i + 3] == 8.toByte()) return b[i + 4].toInt()
            throw IOException("FolderWorX is not open for connections on the phone.")
        } catch (e: LastErrorException) {
            throw IOException("The phone did not answer (${e.errorCode}).")
        } finally {
            c.close(fd)
        }
    }

    override fun listen(arrived: (Socket) -> Unit): Closeable {
        taker = arrived
        val before = bus.get(BLUEZ, adapter, "org.bluez.Adapter1", "Discoverable") == true
        bus.set(BLUEZ, adapter, "org.bluez.Adapter1", "Discoverable", true)
        return Closeable { taker = null; if (!before) runCatching { bus.set(BLUEZ, adapter, "org.bluez.Adapter1", "Discoverable", false) } }
    }

    override fun close() {
        if (registered) runCatching { bus.getRemoteObject(BLUEZ, "/org/bluez", ProfileManager::class.java).UnregisterProfile(DBusPath(PROFILE)) }
        runCatching { bus.disconnect() }
    }

    private companion object { const val BLUEZ = "org.bluez"; const val PROFILE = "/org/folderworx/link" }
}

/** Wi-Fi through NetworkManager. The network is never saved, only kept in memory. */
class LinuxWifi : PrivateWifi {
    private val bus by lazy { systemBus() }
    private lateinit var device: String
    private var before: DBusPath? = null
    private var mine: DBusPath? = null

    private val manager get() = bus.getRemoteObject(NM, ROOT, NetworkManager::class.java)
    private fun active(): DBusPath? = (bus.get(NM, device, "$NM.Device", "ActiveConnection") as? DBusPath)?.takeIf { it.path != "/" }

    override fun check() {
        val devices = try { manager.GetDevices() } catch (e: Exception) { throw NotPossible("NetworkManager is not running: ${words(e)}", e) }
        device = devices.map { it.path }.firstOrNull { (bus.get(NM, it, "$NM.Device", "DeviceType") as? Number)?.toInt() == 2 } ?: throw NotPossible("This computer has no Wi-Fi adapter that NetworkManager looks after.")
        if (bus.get(NM, ROOT, NM, "WirelessEnabled") != true) throw NotPossible("Wi-Fi is switched off.")
    }

    override fun join(name: String, password: String) {
        before = active()?.let { bus.get(NM, it.path, "$NM.Connection.Active", "Connection") as? DBusPath }
        val settings = mapOf<String, Map<String, Variant<*>>>(
            "connection" to mapOf("id" to Variant("FolderWorX"), "uuid" to Variant(UUID.randomUUID().toString()), "type" to Variant("802-11-wireless"), "autoconnect" to Variant(false)),
            "802-11-wireless" to mapOf("ssid" to Variant(name.toByteArray(), "ay"), "mode" to Variant("infrastructure")),
            "802-11-wireless-security" to mapOf("key-mgmt" to Variant("wpa-psk"), "psk" to Variant(password)),
            // Only for the phone: everything else keeps its way out, if there is another.
            "ipv4" to mapOf("method" to Variant("auto"), "never-default" to Variant(true)),
            "ipv6" to mapOf("method" to Variant("disabled")),
        )
        mine = bus.getRemoteObject(NM, "$ROOT/Settings", NetworkSettings::class.java).AddConnectionUnsaved(settings)
        var last = "no answer"
        // A network that has only just been opened may not have been seen yet.
        repeat(3) {
            val a = try { manager.ActivateConnection(mine!!, DBusPath(device), DBusPath("/")) } catch (e: DBusExecutionException) { last = words(e); Thread.sleep(3000); return@repeat }
            val end = System.nanoTime() + 40_000_000_000
            while (System.nanoTime() < end) {
                val state = runCatching { (bus.get(NM, a.path, "$NM.Connection.Active", "State") as Number).toInt() }.getOrDefault(4)
                if (state == 2) return
                if (state >= 3) break
                Thread.sleep(300)
            }
            last = "state ${(bus.get(NM, device, "$NM.Device", "State") as? Number)}"
            Thread.sleep(1500)
        }
        throw IOException("NetworkManager could not join: $last")
    }

    override fun leave() {
        val m = mine ?: return
        mine = null
        runCatching { bus.getRemoteObject(NM, m.path, SavedConnection::class.java).Delete() }
        val b = before ?: return
        before = null
        manager.ActivateConnection(b, DBusPath(device), DBusPath("/"))
        val end = System.nanoTime() + 45_000_000_000
        while (System.nanoTime() < end) { if ((bus.get(NM, device, "$NM.Device", "State") as? Number)?.toInt() == 100) return; Thread.sleep(300) }
        throw IOException("The earlier network did not come back by itself.")
    }

    override fun close() { runCatching { leave() }; runCatching { bus.disconnect() } }

    private companion object { const val NM = "org.freedesktop.NetworkManager"; const val ROOT = "/org/freedesktop/NetworkManager" }
}
