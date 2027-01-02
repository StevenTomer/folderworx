package org.folderworx.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.folderworx.vfs.moveOver
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.Location
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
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
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.LinkedBlockingQueue

/** A device the person has confirmed before. [id] is the fingerprint of its key. */
data class KnownDevice(val id: String, val name: String, val address: String)

enum class Speed(val label: String) { BLUETOOTH("Bluetooth"), WIFI("Wi-Fi"), DIRECT("Wi-Fi Direct") }

/** "Do both screens show this code?" */
class CodeQuestion(val name: String, val code: String) {
    val answer = CompletableFuture<Boolean>()
}

/**
 * Connections to other devices running FolderWorX. On the same network they find each other there.
 * Otherwise Bluetooth finds the device and carries the first words; the data then moves to Wi-Fi when
 * there is a way, and back to Bluetooth when there is not.
 */
class Links(
    /** Where the confirmed devices are kept. */
    private val file: File, private val scope: CoroutineScope, local: FileSystem, volumes: () -> List<SharedVolume>,
    private val radio: Radio, private val direct: PrivateWifi, private val home: LinkHome,
    private val lan: Lan? = null,
    /** Places on this device that no other device gets to see. Paths without links in them. */
    allowed: (String) -> Boolean = { true },
) {
    private val host = Host(local, allowed) { volumes().map { SharedVolume(it.name.replace('/', ' '), it.path) } }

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
    private val triedShared = ConcurrentHashMap<String, Long>()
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
        fresh.moveOver(file)
    }

    val hasBluetooth get() = radio.exists
    /** Whether this device has any way to reach another. */
    val canConnect get() = radio.exists || lan != null
    val isOn get() = radio.isOn
    val myName: String get() = home.name
    /** The system's Bluetooth settings can give the device another name. */
    fun bluetoothName(): String? = radio.name
    fun nameOf(id: String) = _known.value.find { it.id == id }?.name ?: "Device"

    private val me: Identity by lazy { home.identity() }

    // Listening

    private val lanWorks get() = lan?.isAllowed == true
    private val asked get() = _sharing.value || expecting || peers.isNotEmpty()
    /** Whether to keep running in the background. */
    val wanted get() = asked && (radio.isAllowed || lanWorks)
    /** What is on the same network now. Only kept up to date while "Connect a device" is open, or a device is looked for. */
    private val _nearby = MutableStateFlow<List<LanDevice>>(emptyList())
    val nearby: StateFlow<List<LanDevice>> = _nearby
    private var listening = false
    private var bluetoothDoor: RadioDoor? = null
    private var wifiDoor: ServerSocket? = null
    /** For devices on the same network that start there, without Bluetooth. */
    private var lanDoor: ServerSocket? = null
    private var announced: Closeable? = null
    private var looking: Closeable? = null
    private val knocking = Semaphore(6)

    fun setSharing(on: Boolean) {
        _sharing.value = on
        save()
        refresh()
    }

    /** Starts or stops listening, and the notification that goes with it. */
    fun refresh() {
        home.stayOn(wanted)
        work.execute(::showAndLook)
        synchronized(this) {
            if (wanted == listening) return
            listening = wanted
            if (listening) {
                work.execute(::listenBluetooth)
                work.execute(::listenWifi)
                work.execute(::listenLan)
            } else {
                runCatching { bluetoothDoor?.close() }
                runCatching { wifiDoor?.close() }
                wifiDoor = null
                runCatching { lanDoor?.close() }
                lanDoor = null
            }
        }
    }

    private fun listenBluetooth() {
        while (listening) try {
            if (!radio.isAllowed) throw IOException("Not allowed")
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

    private fun listenLan() = runCatching {
        if (!lanWorks) return@runCatching
        ServerSocket(0).use { door ->
            lanDoor = door
            work.execute(::showAndLook)
            while (listening) {
                val s = door.accept()
                // Anybody on the network can knock. Not too many at once.
                if (!knocking.tryAcquire()) { s.close(); continue }
                work.execute { try { runCatching { s.tcpNoDelay = true; meet(RadioConnection(s, ""), false, fast = true) } } finally { knocking.release() } }
            }
        }
    }

    private val showing = Any()
    /** Announces this device while others may connect, and looks for others while somebody wants to see them. */
    private fun showAndLook() = synchronized(showing) {
        val l = lan?.takeIf { it.isAllowed } ?: return
        val port = lanDoor?.localPort
        if (listening && port != null && (_sharing.value || expecting)) {
            if (announced == null) announced = runCatching { l.announce(myName, port, Mark.of(me.id)) }.getOrNull()
        } else { announced?.let { runCatching { it.close() } }; announced = null }
        if (expecting || l.staysAwake && _known.value.isNotEmpty()) {
            if (looking == null) looking = runCatching { l.look { all -> _nearby.value = likely(all.filter { !Mark.fits(it.mark, me.id) }) } }.getOrNull()
        } else { looking?.let { runCatching { it.close() } }; looking = null; _nearby.value = emptyList() }
    }

    /** The confirmed device that made this announcement, if it is one. */
    fun knownAs(d: LanDevice): KnownDevice? = _known.value.find { Mark.fits(d.mark, it.id) }

    // Meeting

    /** Any device may knock, but only a confirmed one gets in, and only while sharing is on or it is connected anyway. */
    private fun meet(c: RadioConnection, client: Boolean, fast: Boolean = false): Peer {
        val s = c.socket
        val stop = timer.schedule({ runCatching { s.close() } }, 100, TimeUnit.SECONDS)
        try {
            val tls = secure(s, client, me)
            val g = greet(tls, client, me, myName, { id -> _known.value.any { it.id == id } && (client || _sharing.value || expecting || peers.containsKey(id)) }, { expecting }, ::confirm)
            val old = _known.value.find { it.id == g.id }
            // Over a network, nobody learns the Bluetooth address.
            val address = c.address.ifEmpty { old?.address.orEmpty() }
            if (g.isNew || old?.name != g.name || old.address != address) {
                _known.update { l -> l.filter { it.id != g.id } + KnownDevice(g.id, g.name, address) }
                save()
            }
            if (client) dialed += g.id else dialed -= g.id
            val p = synchronized(peers) {
                val p = peers[g.id]?.takeIf { it.isUp } ?: Peer(g.id, g.name, host, ::ended).also { peers[g.id] = it; it.ways = { i -> ways(it, i) }; it.busy = { inUse(it) }; it.changed = { work.execute { if (!it.isFast) direct.leave(); changed() } } }
                p.attach(tls, fast)
                p
            }
            changed()
            refresh()
            if (expecting) arrived.value = g.id
            if (client && !fast) work.execute { speedUp(p) }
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
        home.connected(_up.value.isNotEmpty())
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

    /** Connects to a device on the same network. */
    fun connect(d: LanDevice): Peer {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(d.host, d.port), 6000)
            s.tcpNoDelay = true
        } catch (e: IOException) {
            runCatching { s.close() }
            failed += d.mark
            throw IOException("“${d.name}” does not answer. Something, such as a firewall, may be keeping the two devices apart.", e)
        }
        return meet(RadioConnection(s, ""), true, fast = true)
    }

    /** Announcements that led nowhere. A device that ended suddenly leaves one behind for a while, next to its new one. */
    private val failed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private fun likely(all: List<LanDevice>) = all.filter { d -> d.mark !in failed || all.none { it.mark !in failed && it.name == d.name && it.host == d.host } }

    /** Connects to a confirmed device on the same network, trying everything it announced. Null if there is nothing within [patience] ms. */
    private fun connectNearby(id: String, patience: Long): Peer? {
        val l = lan?.takeIf { it.isAllowed } ?: return null
        val tried = HashSet<LanDevice>()
        var problem: IOException? = null
        fun attempt(all: List<LanDevice>): Peer? {
            for (d in all.filter { Mark.fits(it.mark, id) }.sortedBy { it.mark in failed }) {
                if (!tried.add(d)) continue
                try { return connect(d) } catch (e: NotExpected) { throw e } catch (e: IOException) { problem = e }
            }
            return null
        }
        attempt(_nearby.value)?.let { return it }
        val seen = LinkedBlockingQueue<List<LanDevice>>()
        val search = runCatching { l.look { seen.add(it) } }.getOrNull()
        try {
            val start = System.nanoTime()
            while (search != null) {
                // What did not answer may have a successor that is about to show up, but not for long.
                val left = (if (problem == null) patience else minOf(patience, 2500)) - (System.nanoTime() - start) / 1_000_000
                attempt(seen.poll(maxOf(left, 0), TimeUnit.MILLISECONDS) ?: break)?.let { return it }
            }
        } finally { search?.let { work.execute { runCatching { it.close() } } } }
        problem?.let { throw it }
        return null
    }

    private fun dial(k: KnownDevice): Peer {
        var first: IOException? = null
        // Without Bluetooth to fall back on, this is the only chance.
try { connectNearby(k.id, if (k.address.isNotEmpty() && radio.exists && radio.isOn) 2500 else 7000)?.let { return it } } catch (e: NotExpected) { throw e } catch (e: IOException) { first = e }
        if (k.address.isNotEmpty() && radio.exists) try { return connect(k.address) } catch (e: IOException) { throw if (first != null) first!! else e }
        throw first ?: IOException("“${k.name}” is not on this network. Open FolderWorX on it, and switch on “Let my devices connect”." + if (radio.exists) " To reach it without a shared network, use “Connect a device” once over Bluetooth." else "")
    }

    /** For the file system: the device, connecting if necessary. */
    fun find(id: String): Peer {
        peers[id]?.takeIf { it.isUp }?.let { return it }
        val k = _known.value.find { it.id == id } ?: throw IOException("This device is no longer in your list.")
        return synchronized(dialing.getOrPut(id) { Any() }) { peers[id]?.takeIf { it.isUp } ?: dial(k).also { if (it.id != id) throw IOException("Another device answered.") } }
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
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.isPointToPoint && !it.name.startsWith("rmnet") && !isInner(it.name) }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    private fun port() = wifiDoor?.localPort ?: 0

    private fun reach(p: Peer, hosts: List<String>, port: Int, patience: Int) {
        if (port !in 1..65535) return
        // All at once: a device can have addresses that lead nowhere, and waiting for each would take long.
        hosts.take(6).map { h ->
            work.submit {
                runCatching {
                    val s = Socket()
                    try { s.connect(InetSocketAddress(h, port), patience) } catch (e: IOException) { s.close(); throw e }
                    if (p.isFast) s.close() else join(s, true, p.id)
                }
            }
        }.forEach { runCatching { it.get() } }
    }

    /** A sleeping phone can need several seconds to answer on a network that both are on. */
    private fun reachShared(p: Peer, hosts: List<String>, port: Int) {
        val mine = addresses().map { it.substringBeforeLast('.') }
        val likely = hosts.any { it.substringBeforeLast('.') in mine }
        repeat(if (likely) 3 else 1) { if (!p.isFast && p.isUp) reach(p, hosts, port, if (likely) 3000 else 1500) }
    }

    /** Only the side that made the connection does this, or both would do it at once. */
    private fun speedUp(p: Peer, sharedOnly: Boolean = false) {
        val now = System.nanoTime()
        if (sharedOnly) synchronized(triedShared) { if (now - (triedShared[p.id] ?: (now - Long.MAX_VALUE / 2)) < TimeUnit.SECONDS.toNanos(12)) return; triedShared[p.id] = now }
        else
        synchronized(tried) { if (now - (tried[p.id] ?: (now - Long.MAX_VALUE / 2)) < TimeUnit.SECONDS.toNanos(30)) return; tried[p.id] = now }
        runCatching {
            // A network that both are on already.
            val theirs = p.ask(Op.WAYS) { writeByte(SAME_NETWORK); writeInt(port()); val a = addresses(); writeByte(a.size); a.forEach { text(it) } }
            val port = theirs.readInt()
            val hosts = List(theirs.readUnsignedByte()) { theirs.text() }
            // FolderWorX before 0.5.0 doesn't say. It only exists for Android.
            val opens = theirs.available() == 0 || theirs.readBoolean()
            reachShared(p, hosts, port)
            if (p.isFast || !p.isUp || sharedOnly) return
            if (!opens && !direct.canOpen) return
            // Not without asking, if this takes the network away from something else.
            if (direct.isAllowed && !direct.mayStart(p.name)) return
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
        if (!p.isFast && !sharedOnly) direct.leave()
        changed()
    }

    /** The other side of [speedUp]. */
    private fun ways(p: Peer, i: DataInputStream): ByteArray = when (i.readUnsignedByte()) {
        SAME_NETWORK -> {
            val port = i.readInt()
            val hosts = List(i.readUnsignedByte()) { i.text() }
            // Some networks let connections through in one direction only.
            work.execute { Thread.sleep(700); reachShared(p, hosts, port) }
            bytes { writeInt(port()); val a = addresses(); writeByte(a.size); a.forEach { text(it) }; writeBoolean(direct.isAllowed && direct.canOpen) }
        }
        JOIN_MINE -> {
            val name = i.text(); val password = i.text(); val address = i.text(); val port = i.readInt()
            if (direct.isAllowed && direct.mayStart(p.name) && direct.join(name, password)) reach(p, listOf(address), port, 5000)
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
        else if (!p.isFast && p.id in dialed && now - (tried[p.id] ?: now) > TimeUnit.SECONDS.toNanos(15)) work.execute { speedUp(p, sharedOnly = true) }
    }

    /** For the service, which Android may have started again by itself after ending the app. */
    fun resume() { if (wanted) scope.launch(Dispatchers.IO) { refresh() } }

    companion object {
        /** Devices find FolderWorX under this number. */
        val SERVICE: UUID = UUID.fromString("5b0f6c1e-3b7a-4a86-9a1c-f0d1de12f0c5")
        /** Networks for containers and virtual machines, which no other device can be on. */
        fun isInner(name: String) = listOf("docker", "br-", "veth", "virbr", "vmnet", "vboxnet", "lxc", "lxdbr", "podman", "cni").any { name.startsWith(it) }
        private const val SAME_NETWORK = 0
        private const val JOIN_MINE = 1
        private const val OPEN_YOURS = 2
        fun at(id: String, path: String = "/") = Location(Location.PEER, id, path)
    }
}
