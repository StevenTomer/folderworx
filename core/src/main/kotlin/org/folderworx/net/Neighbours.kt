package org.folderworx.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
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

/** Windows computers answer to WS-Discovery. The socket needs a timeout; closing it ends the search. */
suspend fun askWindows(socket: DatagramSocket, found: (Found) -> Unit) {
    val probe = """<?xml version="1.0" encoding="utf-8"?><soap:Envelope xmlns:soap="http://www.w3.org/2003/05/soap-envelope" xmlns:wsa="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:wsd="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:wsdp="http://schemas.xmlsoap.org/ws/2006/02/devprof"><soap:Header><wsa:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</wsa:To><wsa:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</wsa:Action><wsa:MessageID>urn:uuid:${UUID.randomUUID()}</wsa:MessageID></soap:Header><soap:Body><wsd:Probe><wsd:Types>wsdp:Device</wsd:Types></wsd:Probe></soap:Body></soap:Envelope>""".toByteArray()
    runCatching {
        repeat(2) { socket.send(DatagramPacket(probe, probe.size, InetAddress.getByName("239.255.255.250"), 3702)) }
        val buffer = ByteArray(16_384)
        while (currentCoroutineContext().isActive) {
            val p = DatagramPacket(buffer, buffer.size)
            try { socket.receive(p) } catch (_: java.net.SocketTimeoutException) { continue }
            val answer = String(p.data, 0, p.length)
            // Printers and cameras answer as well. Computers call themselves "Computer".
            if ("Computer" !in answer) continue
            val host = p.address.hostAddress ?: continue
            val name = runCatching { p.address.canonicalHostName.takeIf { it != host }?.substringBefore('.') }.getOrNull()
            found(Found(Location.SMB, name ?: "Windows computer", host, 445))
        }
    }
}

/** Home networks have at most 254 addresses here; of a larger one only the part around this device is tried. */
suspend fun knock(found: (Found) -> Unit) {
    val own = runCatching { NetworkInterface.getNetworkInterfaces().toList() }.getOrDefault(emptyList())
        .filter { runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint && !org.folderworx.link.Links.isInner(it.name) }.getOrDefault(false) }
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
