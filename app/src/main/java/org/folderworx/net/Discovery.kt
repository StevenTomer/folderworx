package org.folderworx.net

import android.annotation.SuppressLint
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.folderworx.vfs.Location
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.UUID

data class Found(val scheme: String, val name: String, val host: String, val port: Int, val encrypted: Boolean = true)

/** Servers on the local network, for as long as somebody is looking. A null says that every address has been tried. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION") // The newer resolve call needs API 34.
fun discover(context: Context): Flow<Found?> = callbackFlow {
    val nsd = context.getSystemService(NsdManager::class.java)
    val listeners = ArrayList<NsdManager.DiscoveryListener>()
    val waiting = ArrayDeque<Pair<NsdServiceInfo, String>>()
    val plain = "_webdav._tcp"
    var busy = false

    // Older versions of Android can only look up one name at a time.
    fun next() {
        val (info, scheme) = synchronized(waiting) {
            if (busy) return
            waiting.removeFirstOrNull()?.also { busy = true } ?: return
        }
        fun done() {
            synchronized(waiting) { busy = false }
            next()
        }
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, code: Int) = done()
            override fun onServiceResolved(i: NsdServiceInfo) {
                val address = if (android.os.Build.VERSION.SDK_INT >= 34) i.hostAddresses.firstOrNull { it is Inet4Address } ?: i.host else i.host
                address?.hostAddress?.let { trySend(Found(scheme, i.serviceName, it, i.port, plain !in i.serviceType)) }
                done()
            }
        })
    }

    for ((type, scheme) in listOf("_smb._tcp" to Location.SMB, "_sftp-ssh._tcp" to Location.SFTP, "_ssh._tcp" to Location.SFTP, "_ftp._tcp" to Location.FTP, plain to Location.DAV, "_webdavs._tcp" to Location.DAV)) {
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(i: NsdServiceInfo) {
                synchronized(waiting) { waiting += i to scheme }
                next()
            }
            override fun onServiceLost(i: NsdServiceInfo) = Unit
            override fun onDiscoveryStarted(t: String) = Unit
            override fun onDiscoveryStopped(t: String) = Unit
            override fun onStartDiscoveryFailed(t: String, code: Int) = Unit
            override fun onStopDiscoveryFailed(t: String, code: Int) = Unit
        }
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l) }.onSuccess { listeners += l }
    }

    // Windows computers answer to WS-Discovery instead.
    val lock = context.applicationContext.getSystemService(WifiManager::class.java)?.createMulticastLock("folderworx")
    runCatching { lock?.acquire() }
    val socket = runCatching { DatagramSocket().apply { soTimeout = 1000 } }.getOrNull()
    if (socket != null) launch(Dispatchers.IO) {
        val probe = """<?xml version="1.0" encoding="utf-8"?><soap:Envelope xmlns:soap="http://www.w3.org/2003/05/soap-envelope" xmlns:wsa="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:wsd="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:wsdp="http://schemas.xmlsoap.org/ws/2006/02/devprof"><soap:Header><wsa:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</wsa:To><wsa:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</wsa:Action><wsa:MessageID>urn:uuid:${UUID.randomUUID()}</wsa:MessageID></soap:Header><soap:Body><wsd:Probe><wsd:Types>wsdp:Device</wsd:Types></wsd:Probe></soap:Body></soap:Envelope>""".toByteArray()
        runCatching {
            repeat(2) { socket.send(DatagramPacket(probe, probe.size, InetAddress.getByName("239.255.255.250"), 3702)) }
            val buffer = ByteArray(16_384)
            while (isActive) {
                val p = DatagramPacket(buffer, buffer.size)
                try { socket.receive(p) } catch (_: java.net.SocketTimeoutException) { continue }
                val answer = String(p.data, 0, p.length)
                // Printers and cameras answer as well. Computers call themselves "Computer".
                if ("Computer" !in answer) continue
                val host = p.address.hostAddress ?: continue
                val name = runCatching { p.address.canonicalHostName.takeIf { it != host }?.substringBefore('.') }.getOrNull()
                trySend(Found(Location.SMB, name ?: "Windows computer", host, 445))
            }
        }
    }
    // Many computers and routers announce nothing at all, so knock on every door in the house too.
    launch(Dispatchers.IO) { knock { trySend(it) }; trySend(null) }

    awaitClose {
        listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
        socket?.close()
        runCatching { lock?.release() }
    }
}

/** Home networks have at most 254 addresses here; of a larger one only the part around this device is tried. */
private suspend fun knock(found: (Found) -> Unit) {
    val own = runCatching { NetworkInterface.getNetworkInterfaces().toList() }.getOrDefault(emptyList())
        .filter { runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint }.getOrDefault(false) }
        .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }
    val doors = own.map { it.address }.distinctBy { it.take(3) }.flatMap { a ->
        (1..254).map { n -> InetAddress.getByAddress(byteArrayOf(a[0], a[1], a[2], n.toByte())) }
    }.filter { it !in own }.flatMap { a -> listOf(a to Location.SMB, a to Location.SFTP, a to Location.FTP) }
    val few = Dispatchers.IO.limitedParallelism(64)
    coroutineScope {
        for ((address, scheme) in doors) launch(few) {
            val port = Server.defaultPort(scheme)
            val open = runCatching { Socket().use { it.connect(InetSocketAddress(address, port), 800) } }.isSuccess
            val host = address.hostAddress
            if (open && host != null) found(Found(scheme, windowsName(address) ?: host, host, port))
        }
    }
}

/** Asks a computer for its NetBIOS name, which Windows and Samba usually tell. */
private fun windowsName(address: InetAddress): String? = runCatching {
    // One question: the status of the name "*", spelled the way NetBIOS spells names.
    val ask = byteArrayOf(0x46, 0x57, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0x20) + "CK${"A".repeat(30)}".toByteArray() + byteArrayOf(0, 0, 0x21, 0, 1)
    DatagramSocket().use { s ->
        s.soTimeout = 700
        s.send(DatagramPacket(ask, ask.size, address, 137))
        val p = DatagramPacket(ByteArray(1024), 1024)
        s.receive(p)
        netbiosName(p.data.copyOf(p.length))
    }
}.getOrNull()

/** The computer's name in the answer: the first one that is of kind 0 and not a group. */
internal fun netbiosName(answer: ByteArray): String? {
    val names = 56 // Header, name, type, class, lifetime and length come first.
    val count = answer.getOrNull(names)?.toInt()?.and(0xff) ?: return null
    for (i in 0 until count) {
        val at = names + 1 + i * 18
        if (at + 18 > answer.size) return null
        val group = answer[at + 16].toInt() and 0x80 != 0
        if (answer[at + 15].toInt() == 0 && !group) return String(answer, at, 15, Charsets.ISO_8859_1).trim().filter { it >= ' ' }.ifEmpty { null }
    }
    return null
}
