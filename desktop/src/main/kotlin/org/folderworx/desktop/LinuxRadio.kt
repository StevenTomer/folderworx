package org.folderworx.desktop

import com.sun.jna.LastErrorException
import com.sun.jna.Library
import com.sun.jna.Native
import org.folderworx.desktop.dbus.Adapter
import org.folderworx.desktop.dbus.Agent
import org.folderworx.desktop.dbus.AgentManager
import org.folderworx.desktop.dbus.BluezDevice
import org.folderworx.desktop.dbus.Profile
import org.folderworx.desktop.dbus.ProfileManager
import org.folderworx.link.Links
import org.folderworx.link.Radio
import org.folderworx.link.RadioConnection
import org.folderworx.link.RadioDoor
import org.folderworx.link.StreamSocket
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.FileDescriptor
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.ObjectManager
import org.freedesktop.dbus.types.UInt16
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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

/** A connected Bluetooth socket as Java streams. */
private fun streams(fd: Int, after: () -> Unit = {}): Socket {
    // BlueZ hands over sockets that don't wait.
    c.fcntl(fd, 4, c.fcntl(fd, 3) and 0x800.inv())
    fun gone(e: LastErrorException): IOException? = if (e.errorCode == INTERRUPTED) null else IOException("The Bluetooth connection ended (${e.errorCode}).")
    val input = object : InputStream() {
        override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val t = ByteArray(minOf(len, 16384))
            while (true) try {
                val n = c.read(fd, t, t.size.toLong()).toInt()
                if (n <= 0) return -1
                t.copyInto(b, off, 0, n)
                return n
            } catch (e: LastErrorException) { gone(e)?.let { throw it } }
        }
    }
    val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            var at = off
            while (at < off + len) try {
                val t = b.copyOfRange(at, minOf(off + len, at + 16384))
                at += c.write(fd, t, t.size.toLong()).toInt()
            } catch (e: LastErrorException) { gone(e)?.let { throw it } }
        }
    }
    return StreamSocket(input, output) {
        // A thread may still be reading. It has to come back before the number of this socket can go to somebody else.
        c.shutdown(fd, 2)
        Thread({ Thread.sleep(500); c.close(fd); after() }, "bluetooth end").apply { isDaemon = true }.start()
    }
}

/** Bluetooth through BlueZ, which every Linux desktop uses. */
class LinuxRadio(
    /** Remembers whose keys have to go, even after a crash. */
    private val notes: File? = null,
    /** Whether the device with this address may connect now. */
    private val welcome: (address: String) -> Boolean = { false },
) : Radio {
    class Near(val name: String, val address: String)
    private class State(val adapter: String? = null, val on: Boolean = false, val name: String? = null)

    private val bus = Bus()
    /** What was true when last asked. The screen must not wait for the answer. */
    @Volatile private var state = State()
    override val exists get() = state.adapter != null
    override val isOn get() = state.on
    override val isAllowed get() = true
    override val name get() = state.name

    private fun devices() = bus.now.getRemoteObject(BLUEZ, "/", ObjectManager::class.java).GetManagedObjects()

    fun refresh() {
        state = try {
            devices().entries.filter { "org.bluez.Adapter1" in it.value }.minByOrNull { it.key.path }?.let { (path, types) ->
                val a = types["org.bluez.Adapter1"]!!
                State(path.path, plain(a["Powered"]) == true, plain(a["Alias"])?.toString())
            } ?: State()
        } catch (_: Exception) {
            State()
        }
    }

    private fun adapter(): String { refresh(); return state.adapter?.takeIf { state.on } ?: throw IOException(if (state.adapter == null) "This computer has no Bluetooth." else "Bluetooth is switched off.") }
    private fun pathOf(address: String) = "${state.adapter}/dev_${address.replace(':', '_')}"
    private fun addressOf(path: String) = path.substringAfterLast("/dev_").replace('_', ':')
    override fun nameOf(address: String): String? = runCatching { bus.get(BLUEZ, pathOf(address), "org.bluez.Device1", "Alias")?.toString() }.getOrNull()

    /*
     * The two sides agree on a key for each connection. If only one of them keeps it, BlueZ silently refuses every
     * later connection. So the keys that come from here are removed again. What the person has paired is left alone.
     */
    private val ours = HashSet<String>().apply { runCatching { notes?.readLines()?.let(::addAll) } }
    /** With a connection right now. */
    private val live = HashSet<String>()
    private var theirs = emptySet<String>()
    private fun note() { runCatching { notes?.writeText(ours.joinToString("\n")) } }

    private fun paired() = devices().entries.mapNotNull { (p, t) -> t["org.bluez.Device1"]?.takeIf { plain(it["Paired"]) == true }?.let { p.path to it } }.toMap()

    /** What is paired before anything here is connected is the person's. */
    private fun lookAtKeys() = synchronized(ours) {
        (ours - live).forEach(::forgetKey)
        theirs = runCatching { paired().keys - live }.getOrDefault(emptySet())
    }

    private fun isTheirs(device: String) = device in theirs || runCatching { bus.get(BLUEZ, device, "org.bluez.Device1", "Trusted") == true }.getOrDefault(false)

    private fun connected(device: String) = synchronized(ours) { live += device; if (!isTheirs(device) && ours.add(device)) note() }

    private fun forgetKey(device: String) = synchronized(ours) {
        live -= device
        if (!isTheirs(device)) runCatching { bus.now.getRemoteObject(BLUEZ, device.substringBeforeLast('/'), Adapter::class.java).RemoveDevice(DBusPath(device)) }
        if (ours.remove(device)) note()
    }

    /** Attempts that broke off after agreeing on a key leave one behind, too. */
    private fun forgetBroken() = runCatching {
        for ((path, d) in paired()) if (path !in live && plain(d["Connected"]) != true && (plain(d["UUIDs"]) as? Collection<*>)?.any { it.toString().equals(Links.SERVICE.toString(), true) } == true) forgetKey(path)
    }

    // The service that other devices connect to

    private val calls = ConcurrentHashMap<String, CompletableFuture<Socket>>()
    @Volatile private var visitors: LinkedBlockingQueue<RadioConnection>? = null
    private var registeredOn: DBusConnection? = null
    private var users = 0

    private val profile = object : Profile {
        override fun getObjectPath() = PROFILE
        override fun isRemote() = false
        override fun Release() { synchronized(this@LinuxRadio) { registeredOn = null } }
        override fun RequestDisconnection(device: DBusPath) = Unit
        override fun NewConnection(device: DBusPath, fd: FileDescriptor, properties: Map<String, Variant<*>>) {
            connected(device.path)
            val s = streams(c.dup(fd.intFileDescriptor)) { forgetKey(device.path) }
            val call = calls.remove(device.path)
            val v = visitors
            if (call != null) { if (!call.complete(s)) s.close() } else if (v != null) v.put(RadioConnection(s, addressOf(device.path))) else s.close()
        }
    }

    /**
     * Two devices always agree on a temporary key, and BlueZ asks an agent about that. Desktops have one.
     * This is for systems without: it only lets those in who may use FolderWorX, and only for that.
     */
    private val agent = object : Agent {
        private fun no(): Nothing = throw DBusExecutionException("Not for FolderWorX")
        private fun only(device: DBusPath) { if (!welcome(addressOf(device.path))) no() }
        override fun getObjectPath() = AGENT
        override fun isRemote() = false
        override fun Release() = Unit
        override fun RequestPinCode(device: DBusPath) = no()
        override fun DisplayPinCode(device: DBusPath, code: String) = no()
        override fun RequestPasskey(device: DBusPath) = no()
        override fun DisplayPasskey(device: DBusPath, key: UInt32, entered: UInt16) = no()
        override fun RequestConfirmation(device: DBusPath, key: UInt32) = only(device)
        override fun RequestAuthorization(device: DBusPath) = only(device)
        override fun AuthorizeService(device: DBusPath, uuid: String) = if (uuid.equals(Links.SERVICE.toString(), true)) only(device) else no()
        override fun Cancel() = Unit
    }

    /** BlueZ doesn't tell. These are the programs that bring one: GNOME, KDE, elementary, and Blueman for most others. */
    private fun desktopHasAgent() = runCatching {
        DBusConnectionBuilder.forSessionBus().withShared(false).build().use { it.names.any { n -> n in AGENTS } }
    }.getOrDefault(false)

    /** Other devices only find the service while somebody here uses it. */
    @Synchronized
    private fun begin() {
        users++
        val b = bus.now
        if (registeredOn === b) return
        lookAtKeys()
        try {
            if (registeredOn == null) runCatching { b.unExportObject(PROFILE) }
            b.exportObject(PROFILE, profile)
            b.getRemoteObject(BLUEZ, "/org/bluez", ProfileManager::class.java).RegisterProfile(
                DBusPath(PROFILE), Links.SERVICE.toString(),
                // As on Android: FolderWorX checks the keys itself, so the system should not ask for a pairing.
                mapOf("Name" to Variant("FolderWorX"), "RequireAuthentication" to Variant(false), "RequireAuthorization" to Variant(false), "Channel" to Variant(UInt16(22))),
            )
            registeredOn = b
            runCatching { b.unExportObject(AGENT) }
            if (!desktopHasAgent()) runCatching {
                b.exportObject(AGENT, agent)
                b.getRemoteObject(BLUEZ, "/org/bluez", AgentManager::class.java).run { RegisterAgent(DBusPath(AGENT), "NoInputNoOutput"); RequestDefaultAgent(DBusPath(AGENT)) }
            }
        } catch (e: Exception) {
            users--
            throw IOException("Bluetooth is not ready: ${words(e)}", e)
        }
    }

    @Synchronized
    private fun end() {
        if (--users > 0) return
        users = 0
        registeredOn?.let { b -> runCatching { b.getRemoteObject(BLUEZ, "/org/bluez", ProfileManager::class.java).UnregisterProfile(DBusPath(PROFILE)) }; runCatching { b.unExportObject(PROFILE) }
            runCatching { b.getRemoteObject(BLUEZ, "/org/bluez", AgentManager::class.java).UnregisterAgent(DBusPath(AGENT)) }; runCatching { b.unExportObject(AGENT) } }
        registeredOn = null
    }

    override fun listen(): RadioDoor {
        adapter()
        begin()
        val queue = LinkedBlockingQueue<RadioConnection>()
        visitors = queue
        // BlueZ refuses even the temporary key if this is off. It is on by default, but some tools leave it off.
        val open = state.adapter?.takeIf { runCatching { bus.get(BLUEZ, it, "org.bluez.Adapter1", "Pairable") == false && bus.set(BLUEZ, it, "org.bluez.Adapter1", "Pairable", true).let { true } }.getOrDefault(false) }
        return object : RadioDoor {
            @Volatile private var closed = false
            override fun accept(): RadioConnection {
                while (!closed) {
                    queue.poll(5, TimeUnit.SECONDS)?.let { return it }
                    // Switched off, or BlueZ has been started again: begin anew.
                    refresh()
                    forgetBroken()
                    if (!isOn || synchronized(this@LinuxRadio) { registeredOn } !== bus.now) throw IOException("Bluetooth has gone away.")
                }
                throw IOException("Closed")
            }
            override fun close() {
                if (closed) return
                closed = true
                if (visitors === queue) visitors = null
                if (open != null) runCatching { bus.set(BLUEZ, open, "org.bluez.Adapter1", "Pairable", false) }
                queue.forEach { it.socket.close() }
                end()
            }
        }
    }

    // Reaching out

    override fun connect(address: String): Socket {
        adapter()
        return try {
            throughBluez(address)
        } catch (_: IOException) {
            forgetKey(pathOf(address))
            direct(address)
        }
    }

    private fun throughBluez(address: String): Socket {
        begin()
        val path = pathOf(address)
        val coming = CompletableFuture<Socket>()
        calls[path] = coming
        try {
            bus.now.getRemoteObject(BLUEZ, path, BluezDevice::class.java).ConnectProfile(Links.SERVICE.toString())
            return coming.get(20, TimeUnit.SECONDS)
        } catch (e: DBusExecutionException) {
            throw IOException(words(e), e)
        } catch (e: TimeoutException) {
            throw IOException("No answer", e)
        } finally {
            calls.remove(path)
            if (!coming.isDone) coming.cancel(false)
            end()
        }
    }

    private fun little(address: String) = address.split(':').reversed().map { it.toInt(16).toByte() }.toByteArray()

    /** Without BlueZ: asks the device which channel FolderWorX is on, then connects to it. */
    private fun direct(address: String): Socket {
        val channel = channel(address)
        val fd = c.socket(31, 1, 3)
        try { c.connect(fd, byteArrayOf(31, 0) + little(address) + channel.toByte() + 0, 10) } catch (e: LastErrorException) { c.close(fd); throw IOException("The device did not answer (${e.errorCode}).") }
        connected(pathOf(address))
        return streams(fd) { forgetKey(pathOf(address)) }
    }

    private fun channel(address: String): Int {
        val fd = try { c.socket(31, 5, 0) } catch (e: LastErrorException) { throw IOException("Bluetooth can’t be used (${e.errorCode}).") }
        try {
            c.connect(fd, byteArrayOf(31, 0, 1, 0) + little(address) + ByteArray(4), 14)
            val uuid = ByteBuffer.allocate(16).putLong(Links.SERVICE.mostSignificantBits).putLong(Links.SERVICE.leastSignificantBits).array()
            val question = byteArrayOf(0x35, 0x11, 0x1c) + uuid + byteArrayOf(0xff.toByte(), 0xff.toByte(), 0x35, 5, 0x0a, 0, 0, 0xff.toByte(), 0xff.toByte(), 0)
            c.write(fd, byteArrayOf(6, 0, 1, 0, question.size.toByte()) + question, question.size + 5L)
            val b = ByteArray(4096)
            val n = c.read(fd, b, b.size.toLong()).toInt()
            // In the answer: the protocol RFCOMM (UUID 3), followed by its channel.
            for (i in 0 until n - 4) if (b[i] == 0x19.toByte() && b[i + 1] == 0.toByte() && b[i + 2] == 3.toByte() && b[i + 3] == 8.toByte()) return b[i + 4].toInt()
            throw IOException("FolderWorX is not open for connections there.")
        } catch (e: LastErrorException) {
            throw IOException("The device did not answer (${e.errorCode}).")
        } finally {
            c.close(fd)
        }
    }

    // For "Connect a device"

    /** Phones, computers, and what doesn't say what it is. */
    fun near(): List<Near> = runCatching {
        devices().values.mapNotNull { it["org.bluez.Device1"] }.filter { (plain(it["Adapter"]) as? DBusPath)?.path == state.adapter }.filter { d ->
            // Bluetooth LE gadgets have no class.
            val kind = (plain(d["Class"]) as? Number)?.toInt()?.let { it shr 8 and 0x1f }
            kind != null && kind in listOf(0, 1, 2, 31) || plain(d["Paired"]) == true && kind == null
        }.map { Near(plain(it["Alias"]).toString(), plain(it["Address"]).toString()) }
    }.getOrDefault(emptyList())

    /** Looks around for [seconds], and lets others see this computer meanwhile. */
    fun search(seconds: Int, found: (List<Near>) -> Unit) {
        val path = adapter()
        val a = bus.now.getRemoteObject(BLUEZ, path, Adapter::class.java)
        try {
            runCatching { a.StartDiscovery() }
            repeat(seconds) { Thread.sleep(1000); found(near()) }
        } finally {
            runCatching { a.StopDiscovery() }
        }
    }

    @Volatile private var shownBefore = true
    fun show(on: Boolean) {
        runCatching {
            val a = state.adapter ?: return
            if (on) { shownBefore = bus.get(BLUEZ, a, "org.bluez.Adapter1", "Discoverable") == true; bus.set(BLUEZ, a, "org.bluez.Adapter1", "Discoverable", true) }
            else if (!shownBefore) bus.set(BLUEZ, a, "org.bluez.Adapter1", "Discoverable", false)
        }
    }

    private companion object {
        const val BLUEZ = "org.bluez"; const val PROFILE = "/org/folderworx/link"; const val AGENT = "/org/folderworx/agent"
        val AGENTS = setOf("org.gnome.Shell", "org.kde.kded6", "org.kde.kded5", "org.blueman.Applet", "io.elementary.bluetooth")
    }
}
