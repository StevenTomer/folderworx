package org.folderworx.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.Location
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A device the person has confirmed before. [id] is the fingerprint of its key. */
data class KnownDevice(val id: String, val name: String, val address: String)

enum class Speed(val label: String) { BLUETOOTH("Bluetooth"), WIFI("Wi-Fi"), DIRECT("Wi-Fi Direct") }

/** "Do both screens show this code?" */
class CodeQuestion(val name: String, val code: String) {
    val answer = CompletableFuture<Boolean>()
}

/**
 * Connections to other devices running FolderWorX. Bluetooth finds the device and carries the first
 * words; the data then moves to Wi-Fi when there is a way, and back to Bluetooth when there is not.
 */
class Links(
    /** Where the confirmed devices are kept. */
    private val file: File, private val scope: CoroutineScope, local: FileSystem, volumes: () -> List<SharedVolume>,
    private val radio: Radio, private val direct: PrivateWifi, private val home: LinkHome,
) {
    private val host = Host(local) { volumes().map { SharedVolume(it.name.replace('/', ' '), it.path) } }

    private val _known = MutableStateFlow<List<KnownDevice>>(emptyList())
    val known: StateFlow<List<KnownDevice>> = _known
    private val _sharing = MutableStateFlow(false)
    /** Whether confirmed devices may connect by themselves. */
    val sharing: StateFlow<Boolean> = _sharing
    private val _up = MutableStateFlow<Map<String, Speed>>(emptyMap())
    val up: StateFlow<Map<String, Speed>> = _up
    private val _question = MutableStateFlow<CodeQuestion?>(null)
    val question: StateFlow<CodeQuestion?> = _question
    /** The device that connected last, for whoever is on the "Connect a device" screen. */
    val arrived = MutableStateFlow<String?>(null)

    private val peers = ConcurrentHashMap<String, Peer>()
    private val dialing = ConcurrentHashMap<String, Any>()
    private val dialed = ConcurrentHashMap.newKeySet<String>()
    private val tried = ConcurrentHashMap<String, Long>()
    private val work = Executors.newCachedThreadPool { Thread(it, "link").apply { isDaemon = true } }
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "link timer").apply { isDaemon = true } }

    /** True while "Connect a device" is on the screen. Only then does an unknown device get as far as a question. */
    @Volatile var expecting = false
        set(on) { field = on; refresh() }

    init {
        runCatching {
            val o = JSONObject(file.readText())
            _sharing.value = o.optBoolean("sharing")
            val a = o.getJSONArray("devices")
            _known.value = List(a.length()) { i -> a.getJSONObject(i).run { KnownDevice(getString("id"), getString("name"), getString("address")) } }
        }
    }

    @Synchronized
    private fun save() {
        val a = JSONArray(_known.value.map { JSONObject().put("id", it.id).put("name", it.name).put("address", it.address) })
        val fresh = File(file.path + ".new")
        fresh.writeText(JSONObject().put("sharing", _sharing.value).put("devices", a).toString())
        fresh.renameTo(file)
    }

    val hasBluetooth get() = radio.exists
    val isOn get() = radio.isOn
    val myName: String get() = home.name
    /** The system's Bluetooth settings can give the device another name. */
    fun bluetoothName(): String? = radio.name
    fun nameOf(id: String) = _known.value.find { it.id == id }?.name ?: "Device"

    private val me: Identity by lazy { home.identity() }

    // Listening

    val wanted get() = (_sharing.value || expecting || peers.isNotEmpty()) && radio.isAllowed
    private var listening = false
    private var bluetoothDoor: RadioDoor? = null
    private var wifiDoor: ServerSocket? = null

    fun setSharing(on: Boolean) {
        _sharing.value = on
        save()
        refresh()
    }

    /** Starts or stops listening, and the notification that goes with it. */
    fun refresh() {
        home.stayOn(wanted)
        synchronized(this) {
            if (wanted == listening) return
            listening = wanted
            if (listening) {
                work.execute(::listenBluetooth)
                work.execute(::listenWifi)
            } else {
                runCatching { bluetoothDoor?.close() }
                runCatching { wifiDoor?.close() }
                wifiDoor = null
            }
        }
    }

    private fun listenBluetooth() {
        while (listening) try {
            val door = radio.listen()
            bluetoothDoor = door
            door.use { while (listening) { val c = it.accept(); work.execute { runCatching { meet(c, false) } } } }
        } catch (_: Exception) {
            if (listening) Thread.sleep(3000) // Switched off for now, perhaps.
        }
    }

    private fun listenWifi() = runCatching {
        ServerSocket(0).use { door ->
            wifiDoor = door
            while (listening) {
                val s = door.accept()
                work.execute { runCatching { join(s, false, null) } }
            }
        }
    }

    // Meeting

    /** Bluetooth: any device may knock, but only a confirmed one gets in, and only while sharing is on or it is connected anyway. */
    private fun meet(c: RadioConnection, client: Boolean): Peer {
        val s = c.socket
        val stop = timer.schedule({ runCatching { s.close() } }, 100, TimeUnit.SECONDS)
        try {
            val tls = secure(s, client, me)
            val g = greet(tls, client, me, myName, { id -> _known.value.any { it.id == id } && (client || _sharing.value || expecting || peers.containsKey(id)) }, { expecting }, ::confirm)
            val address = c.address
            val old = _known.value.find { it.id == g.id }
            if (g.isNew || old?.name != g.name || old.address != address) {
                _known.update { l -> l.filter { it.id != g.id } + KnownDevice(g.id, g.name, address) }
                save()
            }
            if (client) dialed += g.id else dialed -= g.id
            val p = synchronized(peers) {
                val p = peers[g.id]?.takeIf { it.isUp } ?: Peer(g.id, g.name, host, ::ended).also { peers[g.id] = it; it.ways = { i -> ways(it, i) }; it.busy = { inUse(it) }; it.changed = { work.execute { if (!it.isFast) direct.leave(); changed() } } }
                p.attach(tls, false)
                p
            }
            changed()
            refresh()
            if (expecting) arrived.value = g.id
            if (client) work.execute { speedUp(p) }
            return p
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        } finally {
            stop.cancel(false)
        }
    }

    private fun confirm(name: String, code: String): Boolean {
        val q = CodeQuestion(name, code)
        if (!_question.compareAndSet(null, q)) return false
        return try { q.answer.get(80, TimeUnit.SECONDS) } catch (_: Exception) { false } finally { _question.value = null }
    }

    /** Wi-Fi: only for a device that is already connected over Bluetooth. */
    private fun join(s: Socket, client: Boolean, expected: String?) {
        val stop = timer.schedule({ runCatching { s.close() } }, 10, TimeUnit.SECONDS)
        try {
            s.tcpNoDelay = true
            val tls = secure(s, client, me)
            val id = peerId(tls)
            val p = peers[id]?.takeIf { it.isUp && _known.value.any { k -> k.id == id } }
            if (p == null || expected != null && id != expected) throw IOException("Not connected")
            p.attach(tls, true)
            changed()
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        } finally {
            stop.cancel(false)
        }
    }

    private fun ended(p: Peer) {
        peers.remove(p.id, p)
        if (peers.isEmpty()) direct.leave()
        changed()
        refresh()
    }

    private fun changed() {
        _up.value = peers.values.filter { it.isUp }.associate { it.id to if (!it.isFast) Speed.BLUETOOTH else if (direct.isUp) Speed.DIRECT else Speed.WIFI }
    }

    // Reaching out

    /** Connects to a device by its Bluetooth address, for the first time or again. */
    fun connect(address: String): Peer {
        if (!radio.exists) throw IOException("This device has no Bluetooth.")
        if (!radio.isAllowed) throw IOException("${home.system} has not allowed FolderWorX to use Bluetooth.")
        if (!radio.isOn) throw IOException("Bluetooth is switched off.")
        val name = _known.value.find { it.address == address }?.name ?: radio.nameOf(address) ?: "The device"
        val s = try {
            radio.connect(address)
        } catch (e: IOException) {
            throw IOException("“$name” does not answer. Bring it near, open FolderWorX on it, and switch on “Let my devices connect”.", e)
        }
        return meet(RadioConnection(s, address), true)
    }

    /** For the file system: the device, connecting if necessary. */
    fun find(id: String): Peer {
        peers[id]?.takeIf { it.isUp }?.let { return it }
        val k = _known.value.find { it.id == id } ?: throw IOException("This device is no longer in your list.")
        return synchronized(dialing.getOrPut(id) { Any() }) { peers[id]?.takeIf { it.isUp } ?: connect(k.address).also { if (it.id != id) throw IOException("Another device answered.") } }
    }

    fun disconnect(id: String) { peers[id]?.close() }

    fun forget(id: String) {
        _known.update { l -> l.filter { it.id != id } }
        save()
        disconnect(id)
    }

    fun stopAll() {
        setSharing(false)
        peers.values.toList().forEach { it.close() }
    }

    // Wi-Fi

    private fun addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.isPointToPoint && !it.name.startsWith("rmnet") }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    private fun port() = wifiDoor?.localPort ?: 0

    private fun reach(p: Peer, hosts: List<String>, port: Int, patience: Int) {
        if (port !in 1..65535) return
        for (h in hosts.take(6)) {
            if (p.isFast) return
            runCatching {
                val s = Socket()
                try { s.connect(InetSocketAddress(h, port), patience) } catch (e: IOException) { s.close(); throw e }
                join(s, true, p.id)
            }
        }
    }

    /** Only the side that made the connection does this, or both would do it at once. */
    private fun speedUp(p: Peer) {
        val now = System.nanoTime()
        synchronized(tried) { if (now - (tried[p.id] ?: (now - Long.MAX_VALUE / 2)) < TimeUnit.SECONDS.toNanos(30)) return; tried[p.id] = now }
        runCatching {
            // A network that both are on already.
            val theirs = p.ask(Op.WAYS) { writeByte(SAME_NETWORK); writeInt(port()); val a = addresses(); writeByte(a.size); a.forEach { text(it) } }
            val port = theirs.readInt()
            reach(p, List(theirs.readUnsignedByte()) { theirs.text() }, port, 1500)
            if (p.isFast || !p.isUp) return
            // Otherwise a private one between the two. Either may be the one that can open it.
            if (direct.isAllowed) direct.open()?.let { g ->
                changed()
                p.ask(Op.WAYS, again = false) { writeByte(JOIN_MINE); text(g.name); text(g.password); text(g.address); writeInt(port()) }
                if (p.isFast) return
                direct.leave()
            }
            val o = p.ask(Op.WAYS, again = false) { writeByte(OPEN_YOURS) }
            if (o.readBoolean() && direct.isAllowed) {
                val name = o.text(); val password = o.text(); val address = o.text(); val at = o.readInt()
                if (direct.join(name, password)) reach(p, listOf(address), at, 5000)
            }
        }
        if (!p.isFast) direct.leave()
        changed()
    }

    /** The other side of [speedUp]. */
    private fun ways(p: Peer, i: DataInputStream): ByteArray = when (i.readUnsignedByte()) {
        SAME_NETWORK -> {
            val port = i.readInt()
            val hosts = List(i.readUnsignedByte()) { i.text() }
            // Some networks let connections through in one direction only.
            work.execute { Thread.sleep(700); reach(p, hosts, port, 1500) }
            bytes { writeInt(port()); val a = addresses(); writeByte(a.size); a.forEach { text(it) } }
        }
        JOIN_MINE -> {
            val name = i.text(); val password = i.text(); val address = i.text(); val port = i.readInt()
            if (direct.isAllowed && direct.join(name, password)) reach(p, listOf(address), port, 5000)
            if (!p.isFast) direct.leave()
            ByteArray(0)
        }
        else -> {
            val g = if (direct.isAllowed) direct.open() else null
            bytes { writeBoolean(g != null); if (g != null) { text(g.name); text(g.password); text(g.address); writeInt(port()) } }
        }
    }

    // Copying goes on with the screen off, on both sides.
    @Volatile private var awake: Long? = null
    private fun inUse(p: Peer) {
        val now = System.nanoTime()
        awake?.let { if (now - it < TimeUnit.SECONDS.toNanos(10)) return }
        awake = now
        home.stayAwake()
        // Wi-Fi may have become possible, or possible again.
        if (!p.isFast && p.id in dialed && now - (tried[p.id] ?: now) > TimeUnit.SECONDS.toNanos(45)) work.execute { speedUp(p) }
    }

    /** For the service, which Android may have started again by itself after ending the app. */
    fun resume() { if (wanted) scope.launch(Dispatchers.IO) { refresh() } }

    companion object {
        /** Devices find FolderWorX under this number. */
        val SERVICE: UUID = UUID.fromString("5b0f6c1e-3b7a-4a86-9a1c-f0d1de12f0c5")
        private const val SAME_NETWORK = 0
        private const val JOIN_MINE = 1
        private const val OPEN_YOURS = 2
        fun at(id: String, path: String = "/") = Location(Location.PEER, id, path)
    }
}
